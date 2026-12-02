'use strict';

const http = require('http');
const https = require('https');
const fs = require('fs');
const fsp = require('fs/promises');
const path = require('path');
const { EventEmitter } = require('events');
const { URL } = require('url');
const util = require('./util');

const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36 OpenDM/1.0';
const MIN_SEG_SIZE = 1024 * 1024; // 1 Mo minimum par segment
const IDLE_TIMEOUT = 45000;       // coupure si aucune activité 45 s
const PROGRESS_INTERVAL = 350;    // ms entre deux événements de progression
const SPEED_INTERVAL = 500;       // ms entre deux calculs de vitesse

let seq = 0;
function makeId() {
  seq = (seq + 1) % 1e6;
  return `dl_${Date.now().toString(36)}_${seq.toString(36)}`;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/**
 * Requête HTTP(S) avec suivi des redirections, timeout d'inactivité
 * et support d'AbortController. Résout sur les en-têtes de réponse.
 */
function request(urlStr, { method = 'GET', headers = {}, signal, redirects = 10 } = {}) {
  return new Promise((resolve, reject) => {
    let left = redirects;
    const go = (u) => {
      let parsed;
      try {
        parsed = new URL(u);
      } catch (err) {
        reject(new Error(`URL invalide : ${u}`));
        return;
      }
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
        reject(new Error(`Protocole non pris en charge : ${parsed.protocol}`));
        return;
      }
      const lib = parsed.protocol === 'https:' ? https : http;
      const req = lib.request(parsed, {
        method,
        headers: {
          'User-Agent': UA,
          'Accept-Encoding': 'identity',
          'Accept': '*/*',
          ...headers
        },
        signal
      }, (res) => {
        const loc = res.headers.location;
        if (res.statusCode >= 300 && res.statusCode < 400 && loc) {
          res.resume();
          left -= 1;
          if (left < 0) {
            reject(new Error('Trop de redirections'));
            return;
          }
          try {
            go(new URL(loc, parsed).toString());
          } catch (err) {
            reject(err);
          }
          return;
        }
        resolve(res);
      });
      req.on('error', (err) => reject(err));
      req.setTimeout(IDLE_TIMEOUT, () => {
        req.destroy(Object.assign(new Error("Délai d'inactivité dépassé"), { code: 'IDLE_TIMEOUT' }));
      });
      req.end();
    };
    go(urlStr);
  });
}

/** Écrit tout un buffer à une position donnée (pwrite avec boucle). */
async function writeAll(fh, buf, pos) {
  let off = 0;
  while (off < buf.length) {
    const { bytesWritten } = await fh.write(buf, off, buf.length - off, pos + off);
    if (bytesWritten <= 0) {
      throw Object.assign(new Error("Écriture impossible sur le disque"), { code: 'WRITE_FAILED' });
    }
    off += bytesWritten;
  }
}

/**
 * Une tâche de téléchargement : multi-segments si le serveur le supporte,
 * reprise après pause/coupure, retries avec backoff, fallback mono-connexion.
 */
class DownloadTask extends EventEmitter {
  constructor(opts = {}) {
    super();
    this.id = opts.id || makeId();
    this.url = opts.url;
    this.dir = opts.dir;
    this.filename = opts.filename ? util.sanitizeFilename(opts.filename) : null;
    this.segments = Math.round(util.clamp(opts.segments ?? 8, 1, 64));
    this.retriesLimit = Math.round(util.clamp(opts.retriesLimit ?? opts.retries ?? 5, 0, 50));
    this.limiter = opts.limiter || null;
    this.resolvePath = opts.resolvePath || null;

    this.status = 'queued'; // queued | active | paused | completed | error | canceled
    this.total = Number(opts.total) || 0;   // 0 = taille inconnue
    this.received = Number(opts.received) || 0;
    this.speed = 0;
    this.error = opts.error || null;
    this.createdAt = opts.createdAt || Date.now();
    this.completedAt = opts.completedAt || null;
    this.finalPath = opts.finalPath || null;

    // Reprise
    this.acceptsRanges = !!opts.acceptsRanges;
    this._segPlans = Array.isArray(opts.segPlans) ? opts.segPlans : [];
    this.knownTotal = Number(opts.knownTotal) || 0;

    this._fh = null;
    this._partPath = null;
    this._controllers = new Set();
    this._pause = false;
    this._abort = false;
    this._fatal = null;
    this._settled = null;
    this._settle = null;
    this._fellBack = false;

    this._lastActivity = 0;
    this._instSpeed = 0;
    this._speedTick = 0;
    this._speedBase = 0;
    this._lastEmit = 0;

    if (this.status === 'active') this.status = 'paused';
  }

  // ------------------------------------------------------------------ état

  get settled() {
    return this._settled || Promise.resolve();
  }

  get partPath() {
    return this._partPath;
  }

  get isActive() {
    return this.status === 'active';
  }

  _stopped() {
    return this._pause || this._abort || !!this._fatal;
  }

  /** Enregistrement pour la persistance. */
  toJSON() {
    return {
      id: this.id,
      url: this.url,
      dir: this.dir,
      filename: this.filename,
      segments: this.segments,
      retriesLimit: this.retriesLimit,
      status: this.status === 'active' ? 'paused' : this.status,
      total: this.total,
      received: this.received,
      error: this.error,
      createdAt: this.createdAt,
      completedAt: this.completedAt,
      finalPath: this.finalPath,
      acceptsRanges: this.acceptsRanges,
      segPlans: this._segPlans.map((s) => ({
        index: s.index, start: s.start, end: s.end, received: s.received, open: !!s.open
      })),
      knownTotal: this.knownTotal
    };
  }

  // --------------------------------------------------------------- contrôle

  pause() {
    if (this.status === 'queued') {
      this.status = 'paused';
      this.error = null;
      this.emit('state');
      return;
    }
    if (this.status !== 'active') return;
    this._pause = true;
    this._abort = false;
    this._killControllers();
  }

  requestCancel() {
    if (this.status === 'queued') {
      this.status = 'canceled';
      this.emit('state');
      return;
    }
    if (this.status !== 'active') return;
    this._abort = true;
    this._pause = false;
    this._killControllers();
  }

  _killControllers() {
    for (const ctrl of this._controllers) {
      try { ctrl.abort(); } catch (_) { /* ignore */ }
    }
  }

  // ------------------------------------------------------------- exécution

  async start() {
    if (this.status === 'active') return;
    this._pause = false;
    this._abort = false;
    this._fatal = null;
    this._fellBack = false;
    this.status = 'active';
    this.error = null;
    this._instSpeed = 0;
    this._lastActivity = Date.now();
    this._speedTick = Date.now();
    this._speedBase = this.received;
    this._settled = new Promise((resolve) => { this._settle = resolve; });
    this.emit('state');

    try {
      await this._probe();
      await this._openFile();
      await this._runWithFallback();
      if (this._pause) throw Object.assign(new Error('paused'), { code: 'PAUSED' });
      if (this._abort) throw Object.assign(new Error('canceled'), { code: 'CANCELED' });
      await this._finish();
      this.status = 'completed';
      this.speed = 0;
      this._instSpeed = 0;
      this.emit('state');
    } catch (err) {
      if (this._pause || (err && err.code === 'PAUSED')) {
        this.status = 'paused';
        this.error = null;
      } else if (this._abort || (err && err.code === 'CANCELED')) {
        this.status = 'canceled';
        this.error = null;
      } else {
        this.status = 'error';
        this.error = err && err.message ? err.message : String(err);
      }
      this.speed = 0;
      this._instSpeed = 0;
      this.emit('state');
    } finally {
      try {
        await this._cleanupRun();
      } catch (_) { /* ignore */ }
      if (this.status === 'canceled') {
        // Annulation : on nettoie immédiatement le fichier partiel.
        try { await this.deletePart(); } catch (_) { /* ignore */ }
      }
      this.emit('state');
      if (this._settle) this._settle();
    }
  }

  async _cleanupRun() {
    this._killControllers();
    await this._closeFH();
    this._controllers.clear();
  }

  /** Interroge le serveur : taille, support des plages, nom du fichier. */
  async _probe() {
    const ctrl = new AbortController();
    this._controllers.add(ctrl);
    try {
      let len = null;
      let ranges = false;
      let ctype = null;
      let cd = null;

      // 1) HEAD (rapide, peut être refusé)
      try {
        const res = await request(this.url, { method: 'HEAD', signal: ctrl.signal });
        if (res.statusCode >= 200 && res.statusCode < 300) {
          len = util.clamp(parseInt(res.headers['content-length'], 10) || 0, 0, Number.MAX_SAFE_INTEGER) || null;
          if (res.headers['content-length'] == null) len = null;
          ranges = /bytes/i.test(String(res.headers['accept-ranges'] || ''));
          ctype = res.headers['content-type'] || null;
          cd = res.headers['content-disposition'] || null;
        }
        res.resume();
      } catch (_) { /* on retombe sur une requête avec plage */ }

      // 2) GET avec plage 0-0 (fiable pour la taille et le support Range)
      if (len === null || !ranges) {
        const res2 = await request(this.url, {
          method: 'GET',
          headers: { Range: 'bytes=0-0' },
          signal: ctrl.signal
        });
        if (res2.statusCode === 206) {
          const cr = util.parseContentRange(res2.headers['content-range']);
          if (cr && cr.total) len = cr.total;
          ranges = true;
        } else if (res2.statusCode === 200) {
          const cl = parseInt(res2.headers['content-length'], 10);
          if (Number.isFinite(cl)) len = cl;
          ranges = false;
        } else if (res2.statusCode >= 400) {
          throw new Error(`Le serveur a répondu HTTP ${res2.statusCode}`);
        }
        ctype = ctype || res2.headers['content-type'] || null;
        cd = cd || res2.headers['content-disposition'] || null;
        res2.destroy();
      }

      const newTotal = len || 0;
      if (this.knownTotal && newTotal && newTotal !== this.knownTotal) {
        // Le fichier a changé côté serveur : on repart de zéro.
        this.total = newTotal;
        await this._resetProgress();
      } else if (!this.knownTotal) {
        this.total = newTotal;
      } else {
        this.total = this.knownTotal;
      }
      this.acceptsRanges = !!(ranges && this.total > 0);

      await this._resolveNames(cd, ctype);
      this._planSegments();
    } finally {
      this._controllers.delete(ctrl);
    }
  }

  /** Détermine le nom final du fichier (nom définitif libre de collision). */
  async _resolveNames(cd, ctype) {
    if (!this.filename) {
      this.filename =
        util.filenameFromDisposition(cd) ||
        util.filenameFromUrl(this.url) ||
        util.filenameFromMime(ctype) ||
        'fichier';
    }
    this.filename = util.sanitizeFilename(this.filename, 'fichier');
    if (!this.finalPath) {
      if (this.resolvePath) {
        this.finalPath = this.resolvePath(this.dir, this.filename);
      } else {
        this.finalPath = util.nextFreePath(this.dir, this.filename, null);
      }
    }
    if (!this._partPath) {
      this._partPath = path.join(this.dir, `.${this.filename}.${this.id}.part`);
    }
  }

  /** Construit (ou restaure) le plan de segments. */
  _planSegments() {
    const existing = this._segPlans;
    const sum = existing.reduce((a, s) => a + (s.received || 0), 0);
    const valid =
      existing.length > 0 &&
      this.knownTotal === this.total &&
      sum === this.received &&
      existing.every((s) => s.open || (s.received || 0) <= s.end - s.start + 1);

    if (valid) return;

    if (this.acceptsRanges && this.total >= MIN_SEG_SIZE) {
      const maxCount = Math.max(1, Math.floor(this.total / MIN_SEG_SIZE));
      const count = Math.max(1, Math.min(this.segments, maxCount));
      const size = Math.ceil(this.total / count);
      const plans = [];
      for (let s = 0, i = 0; s < this.total; s += size, i++) {
        plans.push({
          index: i,
          start: s,
          end: Math.min(s + size - 1, this.total - 1),
          received: 0,
          open: false
        });
      }
      this._segPlans = plans;
    } else {
      this._segPlans = [{
        index: 0,
        start: 0,
        end: this.total > 0 ? this.total - 1 : -1,
        received: this.received,
        open: this.total === 0
      }];
    }
    this.knownTotal = this.total;
  }

  async _resetProgress() {
    this.received = 0;
    this._segPlans = [];
    this.knownTotal = 0;
    if (this._fh) {
      try { await this._fh.truncate(0); } catch (_) { /* ignore */ }
    }
    this._planSegments();
  }

  /** Ouvre (ou reprend) le fichier .part. */
  async _openFile() {
    await fsp.mkdir(this.dir, { recursive: true });
    if (!this._partPath) {
      this._partPath = path.join(this.dir, `.${this.filename}.${this.id}.part`);
    }
    if (!this._fh) {
      this._fh = await fsp.open(this._partPath, fs.constants.O_RDWR | fs.constants.O_CREAT);
    }
    const st = await this._fh.stat();
    const multi = this._segPlans.length > 1;
    if (multi) {
      if (this.total > 0 && st.size > this.total) {
        await this._fh.truncate(this.total);
      }
    } else if (st.size !== this.received) {
      // Mono-connexion : le fichier doit faire exactement `received` octets.
      await this._fh.truncate(Math.max(0, this.received));
    }
  }

  async _closeFH() {
    if (this._fh) {
      const fh = this._fh;
      this._fh = null;
      try { await fh.close(); } catch (_) { /* ignore */ }
    }
  }

  async _runWithFallback() {
    try {
      await this._runSegments();
    } catch (err) {
      if (err && err.code === 'RANGE_UNSUPPORTED' && !this._fellBack && !this._pause && !this._abort) {
        // Le serveur a menti sur le support des plages → mono-connexion.
        this._fellBack = true;
        this._fatal = null;
        this.acceptsRanges = false;
        await this._resetProgress();
        await this._runSegments();
        return;
      }
      throw err;
    }
  }

  async _runSegments() {
    const plans = this._segPlans;
    if (!plans.length) throw new Error('Plan de segments vide');
    if (this._stopped()) return;

    await new Promise((resolve, reject) => {
      let pending = plans.length;
      let firstErr = null;
      const doneOne = () => {
        pending -= 1;
        if (pending === 0) {
          if (firstErr) reject(firstErr);
          else resolve();
        }
      };
      for (const seg of plans) {
        this._runSegmentWorker(seg.index).then(doneOne, (err) => {
          if (!firstErr) firstErr = err;
          if (!this._fatal && !this._pause && !this._abort) {
            this._fatal = err;
            this._killControllers();
          }
          doneOne();
        });
      }
    });
  }

  /**
   * Boucle d'essais d'un segment : fetch → vérification → retry avec backoff.
   * Le segment est re-résolu à chaque itération (le plan peut être reconstruit
   * pendant l'exécution, p. ex. après une remise à zéro sur serveur sans plage).
   */
  async _runSegmentWorker(index) {
    let attempts = 0;
    for (;;) {
      if (this._stopped()) return;
      const seg = this._segPlans[index];
      if (!seg) return;
      try {
        await this._fetchSegment(seg);
        if (this._stopped()) return;
        if (seg.open) return; // flux ouvert terminé
        if (seg.received >= seg.end - seg.start + 1) return; // segment complet
        // Fin prématurée sans erreur
        attempts += 1;
        if (attempts > this.retriesLimit) {
          throw new Error('Transfert interrompu avant la fin du segment');
        }
        await sleep(Math.min(500 * attempts, 5000));
      } catch (err) {
        if (this._stopped()) return;
        if (err && err.code === 'RANGE_UNSUPPORTED') throw err;
        attempts += 1;
        if (attempts > this.retriesLimit) throw err;
        const delay = Math.min(800 * Math.pow(1.6, attempts - 1), 15000) + Math.floor(Math.random() * 300);
        await sleep(delay);
      }
    }
  }

  /** Récupère la portion restante d'un segment et écrit les données. */
  async _fetchSegment(seg) {
    const from = seg.start + seg.received;
    const headers = {};
    if (!(seg.start === 0 && seg.open)) {
      headers.Range = seg.end >= 0 ? `bytes=${from}-${seg.end}` : `bytes=${from}-`;
    }

    const ctrl = new AbortController();
    this._controllers.add(ctrl);
    try {
      const res = await request(this.url, { method: 'GET', headers, signal: ctrl.signal });

      if (res.statusCode === 206) {
        const cr = util.parseContentRange(res.headers['content-range']);
        if (cr && cr.start != null && cr.start !== from) {
          res.destroy();
          if (cr.start === 0 && from > 0) {
            seg.received = 0; // le segment repart de zéro avec la progression totale
            await this._resetProgress();
            return;
          }
          throw Object.assign(new Error('Content-Range inattendu du serveur'), { code: 'RANGE_MISMATCH' });
        }
      } else if (res.statusCode === 200) {
        const multi = this._segPlans.length > 1;
        if (multi) {
          res.destroy();
          throw Object.assign(
            new Error('Le serveur ne supporte pas le téléchargement multi-segments'),
            { code: 'RANGE_UNSUPPORTED' }
          );
        }
        if (seg.received > 0) {
          // Le serveur ignore la plage et renvoie tout depuis le début :
          // on remet à zéro puis on retentera.
          res.destroy();
          seg.received = 0; // le segment (courant) repart de zéro
          await this._resetProgress();
          return;
        }
        // Réponse complète depuis l'octet 0 : on la consomme telle quelle.
      } else if (res.statusCode === 416) {
        res.destroy();
        throw Object.assign(new Error('HTTP 416 — plage non satisfaisable'), { code: 'HTTP_416' });
      } else if (res.statusCode >= 400) {
        res.destroy();
        throw new Error(`Le serveur a répondu HTTP ${res.statusCode}`);
      } else {
        res.destroy();
        throw new Error(`Réponse HTTP inattendue : ${res.statusCode}`);
      }

      let pos = seg.start + seg.received;
      for await (const chunk of res) {
        if (this._stopped()) {
          res.destroy();
          break;
        }
        await writeAll(this._fh, chunk, pos);
        pos += chunk.length;
        seg.received += chunk.length;
        this.received += chunk.length;
        this._tickSpeed();
        this._emitProgress();
        if (this.limiter) await this.limiter.consume(chunk.length);
      }
    } finally {
      this._controllers.delete(ctrl);
    }
  }

  /** Renomme .part → nom définitif. */
  async _finish() {
    if (this.total > 0 && this.received < this.total) {
      throw Object.assign(
        new Error(`Transfert incomplet (${this.received} / ${this.total} octets)`),
        { code: 'INCOMPLETE' }
      );
    }
    await this._closeFH();
    if (!this.finalPath) {
      this.finalPath = this.resolvePath
        ? this.resolvePath(this.dir, this.filename)
        : util.nextFreePath(this.dir, this.filename, null);
    }
    try {
      await fsp.rename(this._partPath, this.finalPath);
    } catch (err) {
      if (err.code === 'EEXIST' || err.code === 'EPERM' || err.code === 'ENOTEMPTY') {
        this.finalPath = this.resolvePath
          ? this.resolvePath(this.dir, this.filename)
          : util.nextFreePath(this.dir, this.filename, null);
        await fsp.rename(this._partPath, this.finalPath);
      } else {
        throw err;
      }
    }
    this.completedAt = Date.now();
  }

  /** Supprime le fichier partiel (annulation / suppression). */
  async deletePart() {
    await this._closeFH();
    if (this._partPath) {
      try { await fsp.unlink(this._partPath); } catch (_) { /* ignore */ }
    }
    this.received = 0;
    this._segPlans = [];
    this.knownTotal = 0;
  }

  // ------------------------------------------------------------- vitesse

  _tickSpeed() {
    const now = Date.now();
    this._lastActivity = now;
    if (now - this._speedTick >= SPEED_INTERVAL) {
      const dt = (now - this._speedTick) / 1000;
      const inst = (this.received - this._speedBase) / dt;
      this._instSpeed = this._instSpeed ? this._instSpeed * 0.55 + inst * 0.45 : inst;
      this._speedTick = now;
      this._speedBase = this.received;
    }
    if (this.status === 'active') {
      this.speed = this._currentSpeed();
    }
  }

  _currentSpeed() {
    if (this.status !== 'active') return 0;
    if (this._lastActivity && Date.now() - this._lastActivity > 2500) return 0;
    return Math.round(this._instSpeed || 0);
  }

  _emitProgress() {
    const now = Date.now();
    if (now - this._lastEmit >= PROGRESS_INTERVAL) {
      this._lastEmit = now;
      this.speed = this._currentSpeed();
      this.emit('progress');
    }
  }
}

module.exports = { DownloadTask, request, makeId };
