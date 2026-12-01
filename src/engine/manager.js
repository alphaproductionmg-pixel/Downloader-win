'use strict';

const fs = require('fs');
const fsp = require('fs/promises');
const path = require('path');
const { EventEmitter } = require('events');
const { DownloadTask } = require('./task');
const { SpeedLimiter } = require('./limiter');
const util = require('./util');

const DEFAULT_SETTINGS = {
  downloadDir: '',
  segments: 8,
  maxConcurrent: 0,     // 0 = illimité
  retries: 5,
  speedLimitKbps: 0,    // 0 = illimitée
  clipboard: true,
  notifications: true,
  theme: 'dark'
};

const HISTORY_LIMIT = 500;
const TASK_LIMIT = 500;
const EMIT_INTERVAL = 300;

/**
 * Gère la file de téléchargements : concurrence illimitée ou plafonnée,
 * persistance de l'état, historique, réglages, limiteur global.
 */
class DownloadManager extends EventEmitter {
  constructor({ stateFile, settings = {} } = {}) {
    super();
    this.stateFile = stateFile;
    this.settings = { ...DEFAULT_SETTINGS, ...settings };
    this.tasks = [];
    this.history = [];
    this.limiter = new SpeedLimiter(0);
    this._reserved = new Set();
    this._saveTimer = null;
    this._emitTimer = null;
    this._lastSave = 0;
    this._byId = new Map();
  }

  // ----------------------------------------------------------- persistance

  load() {
    if (!this.stateFile) return;
    let raw;
    try {
      raw = fs.readFileSync(this.stateFile, 'utf8');
    } catch (_) {
      return;
    }
    let data;
    try {
      data = JSON.parse(raw);
    } catch (_) {
      return;
    }
    if (data.settings) this.settings = { ...DEFAULT_SETTINGS, ...data.settings };
    this.limiter.setRate((this.settings.speedLimitKbps || 0) * 1024);

    this.history = Array.isArray(data.history) ? data.history.slice(-HISTORY_LIMIT) : [];
    this.tasks = [];
    this._byId.clear();
    this._reserved.clear();

    for (const saved of Array.isArray(data.tasks) ? data.tasks : []) {
      if (!saved || !saved.url) continue;
      const status = saved.status === 'active' ? 'paused' : saved.status;
      if (!['queued', 'paused', 'error', 'canceled', 'completed'].includes(status)) continue;
      const task = this._createTask(saved);
      task.status = status;
      if (status === 'completed' && !fs.existsSync(task.finalPath || '')) {
        // Le fichier n'existe plus : on le garde dans l'historique seulement.
        this._pushHistory(task, true);
        continue;
      }
      if (task.finalPath) this._reserved.add(task.finalPath);
      this._attach(task);
      this.tasks.push(task);
    }
    this._trimTasks();
    queueMicrotask(() => this._maybeStart());
  }

  saveNow() {
    if (!this.stateFile) return;
    const data = {
      settings: this.settings,
      tasks: this.tasks.map((t) => t.toJSON()),
      history: this.history.slice(-HISTORY_LIMIT)
    };
    const tmp = `${this.stateFile}.tmp`;
    try {
      fs.writeFileSync(tmp, JSON.stringify(data));
      fs.renameSync(tmp, this.stateFile);
      this._lastSave = Date.now();
    } catch (err) {
      console.error('Sauvegarde impossible :', err.message);
    }
  }

  scheduleSave() {
    if (this._saveTimer) return;
    this._saveTimer = setTimeout(() => {
      this._saveTimer = null;
      this.saveNow();
    }, 600);
  }

  // ------------------------------------------------------------- réglages

  setSettings(partial) {
    const prevMax = this.settings.maxConcurrent;
    const prevDir = this.settings.downloadDir;
    this.settings = { ...this.settings, ...partial };
    this.limiter.setRate((this.settings.speedLimitKbps || 0) * 1024);
    if (this.settings.downloadDir && this.settings.downloadDir !== prevDir) {
      try { fs.mkdirSync(this.settings.downloadDir, { recursive: true }); } catch (_) { /* ignore */ }
    }
    if (this.settings.maxConcurrent !== prevMax) this._maybeStart();
    this.scheduleSave();
    this._scheduleEmit();
    return this.settings;
  }

  // ---------------------------------------------------------------- ajout

  _createTask(opts) {
    return new DownloadTask({
      ...opts,
      segments: opts.segments ?? this.settings.segments,
      retries: opts.retriesLimit ?? opts.retries ?? this.settings.retries,
      limiter: this.limiter,
      resolvePath: (dir, name) => {
        const p = util.nextFreePath(dir, name, this._reserved);
        this._reserved.add(p);
        return p;
      }
    });
  }

  _attach(task) {
    task.on('state', () => {
      this.scheduleSave();
      this._scheduleEmit();
      if (task.status === 'completed') {
        this._pushHistory(task);
        this.emit('completed', task);
        this._maybeStart();
      } else if (task.status === 'error') {
        this.emit('failed', task);
        this._maybeStart();
      } else if (task.status === 'paused' || task.status === 'canceled') {
        this._maybeStart();
      }
    });
    task.on('progress', () => {
      this._scheduleEmit();
      // Progression : sauvegarde espacée (les compteurs restent cohérents
      // même si l'app est tuée brutalement).
      if (Date.now() - this._lastSave > 20000) {
        this._lastSave = Date.now();
        this.scheduleSave();
      }
    });
  }

  hasUrl(url) {
    return this.tasks.some((t) => t.url === url && ['queued', 'active', 'paused'].includes(t.status));
  }

  add({ url, dir, filename, segments } = {}) {
    const normalized = util.normalizeUrl(url) || (util.looksLikeUrl(url) ? url.trim() : null);
    if (!normalized) {
      throw new Error('URL invalide — elle doit commencer par http:// ou https://');
    }
    const targetDir = dir || this.settings.downloadDir || path.join(process.cwd(), 'Downloads');
    const task = this._createTask({ url: normalized, dir: targetDir, filename, segments });
    this._attach(task);
    this.tasks.push(task);
    this._trimTasks();
    this._maybeStart();
    this.scheduleSave();
    this._scheduleEmit();
    return task;
  }

  _trimTasks() {
    const completed = this.tasks.filter((t) => t.status === 'completed');
    if (completed.length > TASK_LIMIT) {
      const excess = completed.slice(0, completed.length - TASK_LIMIT);
      for (const t of excess) {
        this.tasks = this.tasks.filter((x) => x.id !== t.id);
        this._byId.delete(t.id);
        this._pushHistory(t, true);
      }
    }
  }

  // ------------------------------------------------------- file d'attente

  _activeCount() {
    let n = 0;
    for (const t of this.tasks) if (t.status === 'active') n += 1;
    return n;
  }

  _maybeStart() {
    const max = Number(this.settings.maxConcurrent) || 0;
    for (const task of this.tasks) {
      if (max > 0 && this._activeCount() >= max) break;
      if (task.status !== 'queued') continue;
      // start() bascule en 'active' de façon synchrone avant la première await.
      task.start().catch((err) => console.error('Erreur de démarrage :', err));
    }
  }

  // ------------------------------------------------------------- actions

  get(id) {
    return this.tasks.find((t) => t.id === id) || null;
  }

  async pause(id) {
    const t = this.get(id);
    if (!t) return false;
    t.pause();
    this.scheduleSave();
    this._scheduleEmit();
    return true;
  }

  async resume(id) {
    const t = this.get(id);
    if (!t) return false;
    if (t.status === 'paused' || t.status === 'error') {
      t.status = 'queued';
      t.error = null;
      t.emit('state');
      this._maybeStart();
    }
    return true;
  }

  async retry(id) {
    return this.resume(id);
  }

  async cancel(id) {
    const t = this.get(id);
    if (!t) return false;
    if (t.status === 'active') {
      t.requestCancel();
      await t.settled;
    } else if (t.status !== 'canceled') {
      t.status = 'canceled';
      t.emit('state');
    }
    await t.deletePart();
    this.scheduleSave();
    this._scheduleEmit();
    return true;
  }

  async remove(id, { deleteFile = false } = {}) {
    const t = this.get(id);
    if (!t) return false;
    if (t.status === 'active') await this.cancel(id);
    if (deleteFile && t.finalPath) {
      try { await fsp.unlink(t.finalPath); } catch (_) { /* ignore */ }
    }
    if (t.partPath) {
      try { await fsp.unlink(t.partPath); } catch (_) { /* ignore */ }
    }
    this.tasks = this.tasks.filter((x) => x.id !== id);
    if (t.finalPath) this._reserved.delete(t.finalPath);
    this.scheduleSave();
    this._scheduleEmit();
    return true;
  }

  async pauseAll() {
    for (const t of this.tasks) t.pause();
    this.scheduleSave();
    this._scheduleEmit();
  }

  async resumeAll() {
    for (const t of this.tasks) {
      if (t.status === 'paused' || t.status === 'error') {
        t.status = 'queued';
        t.error = null;
        t.emit('state');
      }
    }
    this._maybeStart();
  }

  async clearTerminal() {
    const keep = [];
    for (const t of this.tasks) {
      if (t.status === 'completed' || t.status === 'canceled') {
        this._pushHistory(t, true);
        if (t.finalPath) this._reserved.delete(t.finalPath);
      } else {
        keep.push(t);
      }
    }
    this.tasks = keep;
    this.scheduleSave();
    this._scheduleEmit();
  }

  async clearHistory() {
    this.history = [];
    this.scheduleSave();
    this._scheduleEmit();
  }

  _pushHistory(task, silent) {
    if (task._histDone) return;
    if (task.status !== 'completed' && !silent) return;
    task._histDone = true;
    this.history.push({
      id: task.id,
      url: task.url,
      filename: task.filename,
      path: task.finalPath || null,
      dir: task.dir,
      size: task.total || task.received,
      at: task.completedAt || Date.now()
    });
    if (this.history.length > HISTORY_LIMIT) {
      this.history = this.history.slice(-HISTORY_LIMIT);
    }
  }

  // -------------------------------------------------------------- état

  globalSpeed() {
    let s = 0;
    for (const t of this.tasks) {
      if (t.status === 'active') s += t._currentSpeed();
    }
    return Math.round(s);
  }

  snapshot() {
    let active = 0;
    let queued = 0;
    for (const t of this.tasks) {
      if (t.status === 'active') active += 1;
      else if (t.status === 'queued') queued += 1;
    }
    return {
      tasks: this.tasks.map((t) => ({
        id: t.id,
        url: t.url,
        dir: t.dir,
        filename: t.filename,
        finalPath: t.finalPath,
        partPath: t.partPath,
        status: t.status,
        total: t.total,
        received: t.received,
        speed: t.status === 'active' ? t._currentSpeed() : 0,
        error: t.error,
        createdAt: t.createdAt,
        completedAt: t.completedAt,
        segments: t.segments,
        activeSegments: t.status === 'active' ? t._segPlans.length : 0
      })),
      history: this.history.slice().reverse(),
      settings: { ...this.settings },
      counts: { active, queued, total: this.tasks.length },
      globalSpeed: this.globalSpeed()
    };
  }

  _scheduleEmit() {
    if (this._emitTimer) return;
    this._emitTimer = setTimeout(() => {
      this._emitTimer = null;
      this.emit('update', this.snapshot());
    }, EMIT_INTERVAL);
  }

  async shutdown() {
    if (this._saveTimer) {
      clearTimeout(this._saveTimer);
      this._saveTimer = null;
    }
    if (this._emitTimer) {
      clearTimeout(this._emitTimer);
      this._emitTimer = null;
    }
    for (const t of this.tasks) {
      if (t.status === 'active') t.pause();
    }
    // Laisse aux tâches actives le temps de se stabiliser (500 ms max).
    const active = this.tasks.filter((t) => t.status === 'active');
    await Promise.all(active.map((t) => Promise.race([
      t.settled,
      new Promise((r) => setTimeout(r, 500))
    ])));
    this.saveNow();
  }
}

module.exports = { DownloadManager, DEFAULT_SETTINGS };
