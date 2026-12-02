'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('http');
const fs = require('fs');
const fsp = require('fs/promises');
const os = require('os');
const path = require('path');
const crypto = require('crypto');

const util = require('../src/engine/util');
const { DownloadTask } = require('../src/engine/task');
const { DownloadManager } = require('../src/engine/manager');

// --------------------------------------------------------------- helpers

function sha256(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex');
}

function listen(server) {
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve(server.address().port));
  });
}

function sendSlow(res, buf, slow) {
  if (!slow) { res.end(buf); return; }
  const CHUNK = 16 * 1024;
  let offset = 0;
  const step = () => {
    if (offset >= buf.length) { res.end(); return; }
    const end = Math.min(offset + CHUNK, buf.length);
    res.write(buf.subarray(offset, end));
    offset = end;
    setTimeout(step, 25);
  };
  step();
}

/**
 * Serveur de test : plage (Range) optionnelle, redirection optionnelle,
 * envoi lent optionnel, nom de fichier via Content-Disposition.
 */
function createTestServer(opts = {}) {
  const {
    range = true,
    lieRange = false, // HEAD annonce « bytes » mais les GET rangés renvoient 200 complet
    redirect = false,
    slow = false,
    size = 6 * 1024 * 1024,
    filename = 'rapport final.pdf'
  } = opts;
  const data = crypto.randomBytes(size);

  const server = http.createServer((req, res) => {
    const p = req.url.split('?')[0];
    if (redirect && p === '/redir') {
      res.writeHead(302, { Location: '/file.bin' });
      res.end();
      return;
    }
    if (p !== '/file.bin') {
      res.writeHead(404, { 'Content-Type': 'text/plain' });
      res.end('pas ici');
      return;
    }
    const base = {
      'Content-Type': 'application/octet-stream',
      'Content-Disposition': `attachment; filename="${filename}"`,
      'Accept-Ranges': range ? 'bytes' : 'none'
    };
    if (req.method === 'HEAD') {
      res.writeHead(200, { ...base, 'Content-Length': data.length });
      res.end();
      return;
    }
    const r = req.headers.range;
    if (range && r && !lieRange) {
      const m = /bytes=(\d+)-(\d*)/.exec(r);
      const start = Number(m[1]);
      const end = m[2] ? Number(m[2]) : data.length - 1;
      if (!Number.isFinite(start) || start >= data.length) {
        res.writeHead(416, { 'Content-Range': `bytes */${data.length}` });
        res.end();
        return;
      }
      const slice = data.subarray(start, Math.min(end + 1, data.length));
      res.writeHead(206, {
        ...base,
        'Content-Range': `bytes ${start}-${Math.min(end, data.length - 1)}/${data.length}`,
        'Content-Length': slice.length
      });
      sendSlow(res, slice, slow);
      return;
    }
    res.writeHead(200, { ...base, 'Content-Length': data.length });
    sendSlow(res, data, slow);
  });

  return { server, data };
}

async function tmpDir(prefix = 'opendm-test-') {
  return fsp.mkdtemp(path.join(os.tmpdir(), prefix));
}

function waitFor(cond, { timeout = 30000, interval = 25, label = 'condition' } = {}) {
  return new Promise((resolve, reject) => {
    const started = Date.now();
    const tick = () => {
      let v;
      try { v = cond(); } catch (err) { reject(err); return; }
      if (v) { resolve(v); return; }
      if (Date.now() - started > timeout) {
        reject(new Error(`Délai dépassé en attendant : ${label}`));
        return;
      }
      setTimeout(tick, interval);
    };
    tick();
  });
}

function waitForTaskStatus(task, statuses, timeout = 30000) {
  return waitFor(
    () => statuses.includes(task.status),
    { timeout, label: `statut ${statuses.join('|')} (actuel: ${task.status})` }
  );
}

// ----------------------------------------------------------------- util

test('sanitizeFilename retire les caractères dangereux', () => {
  assert.equal(util.sanitizeFilename('a/b\\c:d*e?.pdf'), 'a_b_c_d_e_.pdf');
  assert.equal(util.sanitizeFilename('..'), 'fichier');
  assert.equal(util.sanitizeFilename(null), 'fichier');
  assert.ok(!util.sanitizeFilename('con\r\nhost.txt').includes('\n'));
});

test('filenameFromDisposition gère quoted et RFC 5987', () => {
  assert.equal(
    util.filenameFromDisposition('attachment; filename="mon fichier.zip"'),
    'mon fichier.zip'
  );
  assert.equal(
    util.filenameFromDisposition("attachment; filename*=UTF-8''caf%C3%A9%20r%C3%A9sum%C3%A9.pdf"),
    'café résumé.pdf'
  );
});

test('parseContentRange extrait start/end/total', () => {
  assert.deepEqual(util.parseContentRange('bytes 100-199/1000'), { start: 100, end: 199, total: 1000 });
  assert.equal(util.parseContentRange(null), null);
});

test('normalizeUrl complète les domaines nus', () => {
  assert.equal(util.normalizeUrl('https://a.b/c.zip'), 'https://a.b/c.zip');
  assert.equal(util.normalizeUrl('example.com/file.zip'), 'https://example.com/file.zip');
  assert.equal(util.normalizeUrl('ftp://a.b/c'), null);
});

// ------------------------------------------------------- téléchargement

test('téléchargement multi-segments : contenu identique + nom depuis l\'en-tête', async () => {
  const { server, data } = createTestServer({ size: 6 * 1024 * 1024 });
  const port = await listen(server);
  const dir = await tmpDir();
  try {
    const task = new DownloadTask({
      url: `http://127.0.0.1:${port}/file.bin`,
      dir,
      segments: 4
    });
    await task.start();
    assert.equal(task.status, 'completed', task.error);
    assert.equal(task.total, data.length);
    assert.equal(task.received, data.length);
    assert.equal(task.filename, 'rapport final.pdf');
    assert.ok(fs.existsSync(task.finalPath), 'fichier final présent');
    const got = await fsp.readFile(task.finalPath);
    assert.equal(sha256(got), sha256(data));
    // aucun fichier .part résiduel
    const leftovers = (await fsp.readdir(dir)).filter((f) => f.endsWith('.part'));
    assert.equal(leftovers.length, 0);
  } finally {
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('serveur sans support Range : bascule en mono-connexion', async () => {
  const { server, data } = createTestServer({ range: false, size: 3 * 1024 * 1024 });
  const port = await listen(server);
  const dir = await tmpDir();
  try {
    const task = new DownloadTask({
      url: `http://127.0.0.1:${port}/file.bin`,
      dir,
      segments: 8
    });
    await task.start();
    assert.equal(task.status, 'completed', task.error);
    assert.equal(task.received, data.length);
    const got = await fsp.readFile(task.finalPath);
    assert.equal(sha256(got), sha256(data));
  } finally {
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('serveur qui ment sur Range : repli mono-connexion automatique', async () => {
  const { server, data } = createTestServer({ lieRange: true, size: 4 * 1024 * 1024 });
  const port = await listen(server);
  const dir = await tmpDir();
  try {
    const task = new DownloadTask({
      url: `http://127.0.0.1:${port}/file.bin`,
      dir,
      segments: 4
    });
    await task.start();
    assert.equal(task.status, 'completed', task.error);
    assert.equal(task.received, data.length);
    const got = await fsp.readFile(task.finalPath);
    assert.equal(sha256(got), sha256(data));
  } finally {
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('redirection HTTP suivie', async () => {
  const { server, data } = createTestServer({ redirect: true, size: 2 * 1024 * 1024 });
  const port = await listen(server);
  const dir = await tmpDir();
  try {
    const task = new DownloadTask({
      url: `http://127.0.0.1:${port}/redir`,
      dir,
      segments: 2
    });
    await task.start();
    assert.equal(task.status, 'completed', task.error);
    const got = await fsp.readFile(task.finalPath);
    assert.equal(sha256(got), sha256(data));
  } finally {
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('pause puis reprise : le fichier reste intact', async () => {
  const { server, data } = createTestServer({ size: 2 * 1024 * 1024, slow: true });
  const port = await listen(server);
  const dir = await tmpDir();
  try {
    const task = new DownloadTask({
      url: `http://127.0.0.1:${port}/file.bin`,
      dir,
      segments: 1
    });
    const running = task.start();
    await waitFor(() => task.received > 32 * 1024, { label: 'premiers octets' });
    task.pause();
    await running;
    assert.equal(task.status, 'paused');
    assert.ok(task.received > 0 && task.received < task.total, 'progression partielle conservée');
    assert.ok(fs.existsSync(task.partPath), 'fichier .part conservé');

    const resumed = task.start();
    await resumed;
    assert.equal(task.status, 'completed', task.error);
    assert.equal(task.received, data.length);
    const got = await fsp.readFile(task.finalPath);
    assert.equal(sha256(got), sha256(data), 'contenu identique après reprise');
  } finally {
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('annulation supprime le fichier partiel', async () => {
  const { server } = createTestServer({ size: 2 * 1024 * 1024, slow: true });
  const port = await listen(server);
  const dir = await tmpDir();
  try {
    const task = new DownloadTask({
      url: `http://127.0.0.1:${port}/file.bin`,
      dir,
      segments: 1
    });
    const running = task.start();
    await waitFor(() => task.received > 16 * 1024, { label: 'premiers octets' });
    task.requestCancel();
    await running;
    assert.equal(task.status, 'canceled');
    const files = await fsp.readdir(dir);
    assert.ok(!files.some((f) => f.endsWith('.part')), 'aucun .part résiduel');
  } finally {
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

// --------------------------------------------------------------- manager

test('pause/reprise contre un serveur SANS Range reste correct', async () => {
  const { server, data } = createTestServer({ range: false, size: 2 * 1024 * 1024, slow: true });
  const port = await listen(server);
  const dir = await tmpDir();
  try {
    const task = new DownloadTask({
      url: `http://127.0.0.1:${port}/file.bin`,
      dir,
      segments: 4
    });
    const running = task.start();
    await waitFor(() => task.received > 32 * 1024, { label: 'premiers octets' });
    task.pause();
    await running;
    assert.equal(task.status, 'paused');

    await task.start(); // reprise : le serveur renverra 200 depuis 0 → remise à zéro propre
    assert.equal(task.status, 'completed', task.error);
    assert.equal(task.received, data.length);
    const got = await fsp.readFile(task.finalPath);
    assert.equal(sha256(got), sha256(data), 'contenu intact après reprise sans Range');
  } finally {
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('manager : concurrence plafonnée respectée', async () => {
  const { server } = createTestServer({ size: 1024 * 1024 });
  const port = await listen(server);
  const dir = await tmpDir();
  const stateFile = path.join(dir, 'state.json');
  const manager = new DownloadManager({ stateFile });
  manager.settings.downloadDir = dir;
  manager.setSettings({ maxConcurrent: 2, segments: 2 });
  let peak = 0;
  const sampler = setInterval(() => {
    const active = manager.tasks.filter((t) => t.status === 'active').length;
    if (active > peak) peak = active;
  }, 5);
  try {
    for (let i = 0; i < 5; i += 1) {
      manager.add({ url: `http://127.0.0.1:${port}/file.bin` });
    }
    await waitFor(
      () => manager.tasks.length === 5 && manager.tasks.every((t) => t.status === 'completed'),
      { timeout: 60000, label: '5 téléchargements terminés' }
    );
    assert.ok(peak <= 2, `concurrence max observée = ${peak} (autorisé : 2)`);
    assert.ok(peak >= 1, 'au moins un actif observé');
  } finally {
    clearInterval(sampler);
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('manager : concurrence illimitée (0) lance tout', async () => {
  const { server } = createTestServer({ size: 512 * 1024 });
  const port = await listen(server);
  const dir = await tmpDir();
  const stateFile = path.join(dir, 'state.json');
  const manager = new DownloadManager({ stateFile });
  manager.settings.downloadDir = dir;
  manager.setSettings({ maxConcurrent: 0, segments: 2 });
  let peak = 0;
  const sampler = setInterval(() => {
    const active = manager.tasks.filter((t) => t.status === 'active').length;
    if (active > peak) peak = active;
  }, 5);
  try {
    for (let i = 0; i < 5; i += 1) {
      manager.add({ url: `http://127.0.0.1:${port}/file.bin` });
    }
    await waitFor(
      () => manager.tasks.length === 5 && manager.tasks.every((t) => t.status === 'completed'),
      { timeout: 60000, label: '5 téléchargements terminés' }
    );
    assert.ok(peak >= 3, `plusieurs simultanés observés (peak=${peak})`);
  } finally {
    clearInterval(sampler);
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('manager : persistance et reprise après rechargement', async () => {
  const { server, data } = createTestServer({ size: 2 * 1024 * 1024, slow: true });
  const port = await listen(server);
  const dir = await tmpDir();
  const stateFile = path.join(dir, 'state.json');
  try {
    const m1 = new DownloadManager({ stateFile });
    m1.settings.downloadDir = dir;
    m1.setSettings({ maxConcurrent: 1, segments: 1 });
    const task = m1.add({ url: `http://127.0.0.1:${port}/file.bin` });
    await waitFor(() => task.received > 32 * 1024, { label: 'progression' });
    task.pause();
    await waitForTaskStatus(task, ['paused']);
    m1.saveNow();

    // « Redémarrage » de l'application
    const m2 = new DownloadManager({ stateFile });
    m2.load();
    assert.equal(m2.tasks.length, 1);
    const restored = m2.tasks[0];
    assert.equal(restored.status, 'paused');
    assert.ok(restored.received > 0, 'progression restaurée');
    assert.equal(restored.url, task.url);

    await m2.resume(restored.id);
    await waitForTaskStatus(restored, ['completed'], 60000);
    const got = await fsp.readFile(restored.finalPath);
    assert.equal(sha256(got), sha256(data));
  } finally {
    server.close();
    await fsp.rm(dir, { recursive: true, force: true });
  }
});

test('manager : URL invalide rejetée', async () => {
  const dir = await tmpDir();
  const manager = new DownloadManager({ stateFile: path.join(dir, 's.json') });
  try {
    assert.throws(() => manager.add({ url: 'pas une url' }), /URL invalide/);
  } finally {
    await fsp.rm(dir, { recursive: true, force: true });
  }
});
