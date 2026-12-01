'use strict';

const { contextBridge, ipcRenderer } = require('electron');

function on(channel, callback) {
  const handler = (_event, ...args) => callback(...args);
  ipcRenderer.on(channel, handler);
  return () => ipcRenderer.removeListener(channel, handler);
}

contextBridge.exposeInMainWorld('api', {
  // Téléchargements
  add: (opts) => ipcRenderer.invoke('downloads:add', opts),
  snapshot: () => ipcRenderer.invoke('downloads:snapshot'),
  action: (id, action) => ipcRenderer.invoke('downloads:action', { id, action }),
  bulk: (action) => ipcRenderer.invoke('downloads:bulk', { action }),

  // Réglages
  getSettings: () => ipcRenderer.invoke('settings:get'),
  setSettings: (partial) => ipcRenderer.invoke('settings:set', partial),
  pickDir: () => ipcRenderer.invoke('dialog:pickDir'),

  // Système
  open: (p) => ipcRenderer.invoke('shell:open', p),
  reveal: (p) => ipcRenderer.invoke('shell:reveal', p),
  clearHistory: () => ipcRenderer.invoke('history:clear'),
  appInfo: () => ipcRenderer.invoke('app:info'),

  // Événements
  onUpdate: (cb) => on('downloads:update', cb),
  onClipboard: (cb) => on('clipboard:url', cb),
  onFocusTab: (cb) => on('downloads:focus-tab', cb)
});
