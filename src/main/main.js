'use strict';

const { app, BrowserWindow, ipcMain, dialog, shell, Notification, clipboard, session, Menu } = require('electron');
const path = require('path');
const fs = require('fs');
const { DownloadManager } = require('../engine/manager');
const util = require('../engine/util');
const { isBlocked } = require('./adblock');

let win = null;
let manager = null;
let clipboardTimer = null;
let lastClipboard = '';

// ------------------------------------------------------------------ fenêtre

function createWindow() {
  win = new BrowserWindow({
    width: 1280,
    height: 820,
    minWidth: 940,
    minHeight: 580,
    show: false,
    backgroundColor: '#0f1420',
    title: 'OpenDM',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
      webviewTag: true,
      spellcheck: false
    }
  });

  Menu.setApplicationMenu(null);
  win.loadFile(path.join(__dirname, '..', 'renderer', 'index.html'));
  win.once('ready-to-show', () => win.show());
  win.on('closed', () => { win = null; });
}

// --------------------------------------- bloqueur de pubs (webview + app)

function hookAdBlock(sess) {
  try {
    sess.webRequest.onBeforeRequest((details, callback) => {
      try {
        if (isBlocked(details.url)) return callback({ cancel: true });
      } catch (_) { /* URL illisible → on laisse passer */ }
      callback({});
    });
  } catch (err) {
    console.error('hookAdBlock :', err);
  }
}

// ------------------------------------------- téléchargements issus du webview

function hookSessionDownloads(sess) {
  sess.on('will-download', (_event, item) => {
    try {
      const url = item.getURL();
      const name = item.getFilename();
      item.cancel();
      if (manager && /^https?:/i.test(url)) {
        manager.add({ url, filename: name || undefined });
        if (win && !win.isDestroyed()) {
          win.webContents.send('downloads:focus-tab', 'downloads');
        }
      }
    } catch (err) {
      console.error('will-download :', err);
    }
  });
}

// --------------------------------------------------------------------- IPC

function registerIpc() {
  ipcMain.handle('app:info', () => ({
    version: app.getVersion(),
    downloadDir: manager.settings.downloadDir,
    platform: process.platform
  }));

  ipcMain.handle('downloads:add', (_e, opts) => {
    try {
      const task = manager.add(opts || {});
      return { ok: true, id: task.id };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('downloads:snapshot', () => manager.snapshot());

  ipcMain.handle('downloads:action', async (_e, { id, action } = {}) => {
    try {
      const t = manager.get(id);
      if (!t) return { ok: false, error: 'Téléchargement introuvable' };
      switch (action) {
        case 'pause': return { ok: await manager.pause(id) };
        case 'resume':
        case 'retry': return { ok: await manager.resume(id) };
        case 'cancel': return { ok: await manager.cancel(id) };
        case 'remove': return { ok: await manager.remove(id) };
        case 'deleteFile': return { ok: await manager.remove(id, { deleteFile: true }) };
        case 'open': {
          const target = t.finalPath && fs.existsSync(t.finalPath)
            ? t.finalPath
            : (t.dir || '');
          if (!target) return { ok: false, error: 'Chemin introuvable' };
          const err = await shell.openPath(target);
          return { ok: !err, error: err || undefined };
        }
        case 'reveal': {
          const target = t.finalPath && fs.existsSync(t.finalPath)
            ? t.finalPath
            : (t.partPath && fs.existsSync(t.partPath) ? t.partPath : t.dir);
          if (!target) return { ok: false, error: 'Chemin introuvable' };
          shell.showItemInFolder(target);
          return { ok: true };
        }
        case 'openDir': {
          if (!t.dir) return { ok: false, error: 'Dossier introuvable' };
          const err = await shell.openPath(t.dir);
          return { ok: !err, error: err || undefined };
        }
        default:
          return { ok: false, error: `Action inconnue : ${action}` };
      }
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('downloads:bulk', async (_e, { action } = {}) => {
    try {
      switch (action) {
        case 'pauseAll': await manager.pauseAll(); return { ok: true };
        case 'resumeAll': await manager.resumeAll(); return { ok: true };
        case 'clearTerminal': await manager.clearTerminal(); return { ok: true };
        default: return { ok: false, error: `Action inconnue : ${action}` };
      }
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('settings:get', () => ({ ...manager.settings }));

  ipcMain.handle('settings:set', (_e, partial) => {
    try {
      return { ok: true, settings: manager.setSettings(partial || {}) };
    } catch (err) {
      return { ok: false, error: err.message };
    }
  });

  ipcMain.handle('dialog:pickDir', async () => {
    const res = await dialog.showOpenDialog(win, {
      title: 'Choisir le dossier de téléchargement',
      properties: ['openDirectory', 'createDirectory'],
      defaultPath: manager.settings.downloadDir || app.getPath('downloads')
    });
    return res.canceled ? null : res.filePaths[0];
  });

  ipcMain.handle('shell:open', async (_e, p) => {
    if (!p) return { ok: false };
    const err = await shell.openPath(p);
    return { ok: !err, error: err || undefined };
  });

  ipcMain.handle('shell:reveal', (_e, p) => {
    if (!p) return { ok: false };
    shell.showItemInFolder(p);
    return { ok: true };
  });

  ipcMain.handle('history:clear', async () => {
    await manager.clearHistory();
    return { ok: true };
  });
}

// ------------------------------------------------------------ presse-papiers

function startClipboardWatch() {
  if (clipboardTimer) clearInterval(clipboardTimer);
  clipboardTimer = setInterval(() => {
    if (!manager || !manager.settings.clipboard) return;
    if (!win || win.isDestroyed() || !win.isFocused()) return;
    let text = '';
    try { text = clipboard.readText(); } catch (_) { return; }
    if (!text) return;
    text = text.trim();
    if (!text || text === lastClipboard) return;
    lastClipboard = text;
    const url = util.looksLikeUrl(text) ? text : null;
    if (url && !manager.hasUrl(url)) {
      win.webContents.send('clipboard:url', url);
    }
  }, 2500);
}

// -------------------------------------------------------------- démarrage

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (win) {
      if (win.isMinimized()) win.restore();
      win.focus();
    }
  });

  app.whenReady().then(() => {
    const stateFile = path.join(app.getPath('userData'), 'opendm-state.json');
    const defaultDir = managerDir();
    manager = new DownloadManager({ stateFile });
    manager.load();
    if (!manager.settings.downloadDir) {
      manager.setSettings({ downloadDir: defaultDir });
    }
    try { fs.mkdirSync(manager.settings.downloadDir, { recursive: true }); } catch (_) { /* ignore */ }

    manager.on('completed', (task) => {
      if (!manager.settings.notifications) return;
      if (Notification.isSupported()) {
        new Notification({
          title: 'Téléchargement terminé',
          body: task.filename || task.url
        }).show();
      }
    });
    manager.on('failed', (task) => {
      if (!manager.settings.notifications) return;
      if (Notification.isSupported()) {
        new Notification({
          title: 'Échec du téléchargement',
          body: `${task.filename || task.url} — ${task.error || 'erreur inconnue'}`
        }).show();
      }
    });
    manager.on('update', (snap) => {
      if (win && !win.isDestroyed()) {
        win.webContents.send('downloads:update', snap);
      }
    });

    registerIpc();
    hookSessionDownloads(session.defaultSession);
    hookSessionDownloads(session.fromPartition('persist:opendm-browser'));
    hookAdBlock(session.defaultSession);
    hookAdBlock(session.fromPartition('persist:opendm-browser'));

    app.on('web-contents-created', (_e, wc) => {
      if (wc.getType() === 'webview') {
        wc.setWindowOpenHandler(({ url }) => {
          // Pop-up publicitaire → avale silencieusement ; lien normal → même onglet.
          if (isBlocked(url)) return { action: 'deny' };
          if (/^https?:/i.test(url)) wc.loadURL(url);
          return { action: 'deny' };
        });
        // Empêche la page (ou une redirection) de forcer la navigation vers une pub.
        wc.on('will-navigate', (event, url) => {
          if (isBlocked(url)) event.preventDefault();
        });
        wc.on('will-redirect', (event, url) => {
          if (isBlocked(url)) event.preventDefault();
        });
      }
    });

    createWindow();
    startClipboardWatch();
  });

  app.on('window-all-closed', () => {
    app.quit();
  });

  app.on('before-quit', async (e) => {
    e.preventDefault();
    if (clipboardTimer) clearInterval(clipboardTimer);
    try {
      if (manager) await manager.shutdown();
    } catch (_) { /* ignore */ }
    app.exit(0);
  });
}

function managerDir() {
  try {
    return path.join(app.getPath('downloads'), 'OpenDM');
  } catch (_) {
    return path.join(app.getPath('home'), 'Downloads', 'OpenDM');
  }
}
