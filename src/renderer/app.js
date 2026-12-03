'use strict';

/* ============================================================
   OpenDM — interface (renderer)
   ============================================================ */

const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => Array.from(document.querySelectorAll(sel));

const state = {
  snapshot: { tasks: [], history: [], settings: {}, counts: { active: 0, queued: 0, total: 0 }, globalSpeed: 0 },
  filter: 'all',
  tab: 'downloads',
  rows: new Map(),
  historyRows: new Map(),
  clipboardUrl: null,
  grabLinks: []
};

const STATUS_FR = {
  queued: 'En attente',
  active: 'En cours',
  paused: 'En pause',
  completed: 'Terminé',
  error: 'Erreur',
  canceled: 'Annulé'
};

// ---------------------------------------------------------- formatage

function fmtBytes(n) {
  if (!Number.isFinite(n) || n <= 0) return '0 o';
  const units = ['o', 'Ko', 'Mo', 'Go', 'To'];
  let i = 0;
  let v = n;
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i += 1; }
  return `${v >= 100 || i === 0 ? Math.round(v) : v.toFixed(1)} ${units[i]}`;
}

function fmtSpeed(n) {
  if (!n || n < 1) return '0 o/s';
  return `${fmtBytes(n)}/s`;
}

function fmtEta(task) {
  if (task.status !== 'active' || !task.total || !task.speed) return null;
  const rest = task.total - task.received;
  if (rest <= 0) return null;
  let s = Math.round(rest / task.speed);
  if (s < 60) return `${s} s`;
  if (s < 3600) return `${Math.floor(s / 60)} min ${s % 60} s`;
  return `${Math.floor(s / 3600)} h ${Math.floor((s % 3600) / 60)} min`;
}

function fmtDate(ts) {
  if (!ts) return '';
  const d = new Date(ts);
  return d.toLocaleString('fr-FR', {
    day: '2-digit', month: '2-digit', year: 'numeric',
    hour: '2-digit', minute: '2-digit'
  });
}

function extOf(name) {
  const m = /\.([A-Za-z0-9]{1,8})$/.exec(name || '');
  return m ? m[1].toLowerCase() : '';
}

function iconFor(name, url) {
  const ext = extOf(name) || extOf(url || '');
  if (['mp4', 'mkv', 'webm', 'avi', 'mov', 'flv', 'mpg', 'ts', 'm4v'].includes(ext)) return '🎬';
  if (['mp3', 'flac', 'wav', 'ogg', 'm4a', 'aac', 'opus', 'wma'].includes(ext)) return '🎵';
  if (['zip', 'rar', '7z', 'tar', 'gz', 'bz2', 'xz', 'iso'].includes(ext)) return '📦';
  if (['exe', 'msi', 'apk', 'dmg', 'deb', 'rpm', 'appimage'].includes(ext)) return '🖥️';
  if (['jpg', 'jpeg', 'png', 'gif', 'webp', 'svg', 'bmp'].includes(ext)) return '🖼️';
  if (['pdf', 'epub', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'txt', 'csv'].includes(ext)) return '📄';
  return '📁';
}

function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, (c) => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
  ));
}

// ------------------------------------------------------------ onglets

function switchTab(name) {
  state.tab = name;
  $$('.tab').forEach((b) => b.classList.toggle('active', b.dataset.tab === name));
  $$('.view').forEach((v) => v.classList.toggle('active', v.id === `view-${name}`));
  if (name === 'downloads') renderList();
  if (name === 'history') renderHistory();
}

$$('.tab').forEach((b) => b.addEventListener('click', () => switchTab(b.dataset.tab)));

// ------------------------------------------------------ liste des tâches

function taskMatchesFilter(t) {
  const f = state.filter;
  if (f === 'all') return true;
  if (f === 'queued') return t.status === 'queued' || t.status === 'canceled';
  return t.status === f;
}

function createRow(t) {
  const el = document.createElement('div');
  el.className = 'dl-item';
  el.dataset.id = t.id;
  el.innerHTML = `
    <div class="dl-icon">${iconFor(t.filename, t.url)}</div>
    <div class="dl-main">
      <div class="dl-name" title="${esc(t.url)}"></div>
      <div class="dl-sub"></div>
    </div>
    <div class="dl-actions"></div>
    <div class="dl-progress">
      <div class="bar"><i></i></div>
      <span class="dl-pct">—</span>
    </div>
    <div class="dl-meta"></div>
  `;
  el.querySelector('.dl-name').addEventListener('click', () => api.action(t.id, 'open'));
  return el;
}

function actionButtons(t) {
  const btns = [];
  const b = (label, action, title, cls = 'ghost') =>
    `<button class="btn small ${cls}" data-act="${action}" title="${title}">${label}</button>`;

  if (t.status === 'active' || t.status === 'queued') {
    btns.push(b('⏸', 'pause', 'Mettre en pause'));
  }
  if (t.status === 'paused' || t.status === 'error') {
    btns.push(b('▶', 'resume', t.status === 'error' ? 'Réessayer' : 'Reprendre', 'primary'));
  }
  if (t.status === 'active' || t.status === 'queued' || t.status === 'paused') {
    btns.push(b('✕', 'cancel', 'Annuler le téléchargement'));
  }
  if (t.status === 'error' || t.status === 'canceled') {
    btns.push(b('🗑', 'deleteFile', 'Supprimer et effacer les données'));
  }
  btns.push(b('📂', 'open', 'Ouvrir le fichier ou le dossier'));
  btns.push(b('🔎', 'reveal', 'Afficher dans le dossier'));
  btns.push(b('✕', 'remove', 'Retirer de la liste'));
  return btns.join('');
}

function updateRow(el, t) {
  el.classList.remove('status-active', 'status-completed', 'status-error', 'status-paused', 'status-queued', 'status-canceled');
  el.classList.add(`status-${t.status}`);

  el.querySelector('.dl-icon').textContent = iconFor(t.filename, t.url);
  const nameEl = el.querySelector('.dl-name');
  nameEl.textContent = t.filename || t.url;
  nameEl.title = t.url;

  const sub = el.querySelector('.dl-sub');
  const parts = [];
  if (t.total > 0) parts.push(`${fmtBytes(t.received)} / ${fmtBytes(t.total)}`);
  else if (t.received > 0) parts.push(fmtBytes(t.received));
  if (t.activeSegments > 1) parts.push(`${t.activeSegments} segments`);
  parts.push(t.dir || '');
  sub.textContent = parts.join(' · ');
  sub.title = parts.join(' · ');

  const bar = el.querySelector('.bar');
  const pctEl = el.querySelector('.dl-pct');
  bar.classList.remove('indeterminate', 'done', 'err');
  const pct = t.total > 0 ? Math.min(100, (t.received / t.total) * 100) : null;
  bar.querySelector('i').style.width = pct != null ? `${pct}%` : '0%';

  if (t.status === 'completed') {
    bar.classList.add('done');
    pctEl.textContent = '100 %';
  } else if (t.status === 'error') {
    bar.classList.add('err');
    pctEl.textContent = pct != null ? `${Math.round(pct)} %` : '—';
  } else if (t.status === 'active' && pct == null) {
    bar.classList.add('indeterminate');
    pctEl.textContent = '…';
  } else {
    pctEl.textContent = pct != null ? `${Math.round(pct)} %` : (t.received > 0 ? fmtBytes(t.received) : '—');
  }

  const meta = el.querySelector('.dl-meta');
  const bits = [`<span class="st st-${t.status}">${STATUS_FR[t.status] || t.status}</span>`];
  if (t.status === 'active') {
    bits.push(`<span>${fmtSpeed(t.speed)}</span>`);
    const eta = fmtEta(t);
    if (eta) bits.push(`<span>restant ${eta}</span>`);
  }
  if (t.status === 'completed' && t.total > 0) bits.push(`<span>${fmtBytes(t.total)}</span>`);
  if (t.status === 'queued') bits.push(`<span>position</span>`);
  bits.push(`<span>${fmtDate(t.createdAt)}</span>`);
  meta.innerHTML = bits.join('');

  const actions = el.querySelector('.dl-actions');
  const sig = actionButtons(t);
  if (actions.dataset.sig !== sig) {
    actions.dataset.sig = sig;
    actions.innerHTML = sig;
  }

  let errEl = el.querySelector('.dl-err');
  if (t.status === 'error' && t.error) {
    if (!errEl) {
      errEl = document.createElement('div');
      errEl.className = 'dl-err';
      el.appendChild(errEl);
    }
    errEl.textContent = t.error;
    errEl.title = t.error;
  } else if (errEl) {
    errEl.remove();
  }
}

function renderList() {
  const list = $('#downloadList');
  const tasks = state.snapshot.tasks.filter(taskMatchesFilter);
  const visibleIds = new Set(tasks.map((t) => t.id));

  // suppressions
  for (const [id, el] of state.rows) {
    if (!visibleIds.has(id)) {
      el.remove();
      state.rows.delete(id);
    }
  }
  // ajouts / MAJ
  for (const t of tasks) {
    let el = state.rows.get(t.id);
    if (!el) {
      el = createRow(t);
      state.rows.set(t.id, el);
      list.appendChild(el);
    } else if (el.parentNode !== list) {
      list.appendChild(el);
    }
    updateRow(el, t);
  }

  const isEmpty = state.snapshot.tasks.length === 0;
  $('#emptyState').hidden = !isEmpty;
  $('#downloadList').style.display = isEmpty ? 'none' : '';
}

// delegation d'actions sur la liste
$('#downloadList').addEventListener('click', (e) => {
  const btn = e.target.closest('button[data-act]');
  if (!btn) return;
  const id = btn.closest('.dl-item').dataset.id;
  const act = btn.dataset.act;
  if (act === 'remove') {
    if (!confirm('Retirer ce téléchargement de la liste ?')) return;
  }
  api.action(id, act).then((res) => {
    if (res && res.ok === false && res.error) toast(res.error, null);
  });
});

// ------------------------------------------------------------- filtres

$('#filters').addEventListener('click', (e) => {
  const chip = e.target.closest('.chip');
  if (!chip) return;
  state.filter = chip.dataset.filter;
  $$('#filters .chip').forEach((c) => c.classList.toggle('active', c === chip));
  renderList();
});

// -------------------------------------------------------- ajout d'URLs

async function addUrls(lines) {
  const urls = lines
    .map((s) => s.trim())
    .filter(Boolean)
    .slice(0, 5000); // garde-fou anti-erreur, pas une limite produit
  if (!urls.length) return { ok: 0 };
  let ok = 0;
  let lastErr = null;
  for (const u of urls) {
    const res = await api.add({ url: u });
    if (res && res.ok) ok += 1;
    else lastErr = (res && res.error) || 'erreur inconnu';
  }
  switchTab('downloads');
  if (ok < urls.length && lastErr) toast(lastErr, null);
  return { ok, error: lastErr };
}

$('#btnQuickAdd').addEventListener('click', async () => {
  const input = $('#quickUrl');
  const v = input.value.trim();
  if (!v) return;
  const res = await addUrls([v]);
  if (res.ok) input.value = '';
});

$('#quickUrl').addEventListener('keydown', (e) => {
  if (e.key === 'Enter') $('#btnQuickAdd').click();
});

function openModal(id) { $(`#${id}`).hidden = false; }
function closeModal(id) { $(`#${id}`).hidden = true; }

$$('[data-close]').forEach((b) => b.addEventListener('click', () => closeModal(b.dataset.close)));
$$('.modal').forEach((m) => m.addEventListener('click', (e) => {
  if (e.target === m) m.hidden = true;
}));

$('#btnAddUrl').addEventListener('click', () => {
  $('#addUrls').value = '';
  openModal('modalAdd');
  $('#addUrls').focus();
});
$('#btnEmptyAdd').addEventListener('click', () => $('#btnAddUrl').click());
$('#btnImport').addEventListener('click', () => $('#btnAddUrl').click());

$('#btnAddConfirm').addEventListener('click', async () => {
  const lines = $('#addUrls').value.split(/\r?\n/);
  await addUrls(lines);
  closeModal('modalAdd');
});

$('#btnEmptyBrowser').addEventListener('click', () => switchTab('browser'));

// ------------------------------------------------------- actions globales

$('#btnPauseAll').addEventListener('click', () => api.bulk('pauseAll'));
$('#btnResumeAll').addEventListener('click', () => api.bulk('resumeAll'));
$('#btnClearDone').addEventListener('click', () => api.bulk('clearTerminal'));
$('#btnClearHistory').addEventListener('click', async () => {
  if (confirm('Vider tout l\'historique ?')) await api.clearHistory();
});

// ------------------------------------------------------------- thème

function applyTheme(theme) {
  document.documentElement.dataset.theme = theme === 'light' ? 'light' : 'dark';
}

$('#btnTheme').addEventListener('click', async () => {
  const next = document.documentElement.dataset.theme === 'light' ? 'dark' : 'light';
  applyTheme(next);
  await api.setSettings({ theme: next });
});

// ------------------------------------------------------- navigateur

const webview = $('#webview');

$('#bBack').addEventListener('click', () => { if (webview.canGoBack()) webview.goBack(); });
$('#bForward').addEventListener('click', () => { if (webview.canGoForward()) webview.goForward(); });
$('#bReload').addEventListener('click', () => webview.reload());
$('#bHome').addEventListener('click', () => webview.loadURL(new URL('start.html', location.href).href));

$('#bUrl').addEventListener('keydown', (e) => {
  if (e.key !== 'Enter') return;
  let v = $('#bUrl').value.trim();
  if (!v) return;
  if (!/^[a-z][a-z0-9+.-]*:\/\//i.test(v)) {
    v = /^[\w.-]+\.[a-z]{2,}/i.test(v) ? 'https://' + v : 'https://www.google.com/search?q=' + encodeURIComponent(v);
  }
  webview.loadURL(v);
});

webview.addEventListener('did-start-loading', () => {
  $('#bProgress').classList.remove('done');
  $('#bProgress').style.width = '55%';
});
webview.addEventListener('did-stop-loading', () => {
  $('#bProgress').style.width = '100%';
  setTimeout(() => $('#bProgress').classList.add('done'), 250);
});
webview.addEventListener('did-navigate', (e) => { $('#bUrl').value = e.url; });
webview.addEventListener('did-navigate-in-page', (e) => { $('#bUrl').value = e.url; });

// ------------------------------------- CSS anti-pub (emplacements vides)
const AD_CSS = [
  'ins.adsbygoogle', '.adsbygoogle', 'ins[id^="aswift_"]', 'iframe[id^="aswift_"]',
  'div[id^="div-gpt-ad"]', 'div[id^="google_ads"]', '.ad-banner', '.ad-container',
  '.ads-wrapper', '.ads-container', '[data-ad-slot]', '[data-ad-client]',
  '.sponsored-post', '.taboola', '.OUTBRAIN', '.outbrain', 'amp-ad',
  '.sticky-ad', '#sticky-ad'
].join(',');
webview.addEventListener('did-finish-load', () => {
  try { Promise.resolve(webview.insertCSS(AD_CSS)).catch(() => {}); } catch (_) { /* ignore */ }
});
webview.addEventListener('page-title-updated', (e) => {
  document.title = e.title ? `${e.title} — OpenDM` : 'OpenDM';
});

$('#bDl').addEventListener('click', () => {
  const url = $('#bUrl').value.trim();
  if (/^https?:/i.test(url)) addUrls([url]);
});

// --------------------------------------------------- capture de liens

$('#bGrab').addEventListener('click', async () => {
  try {
    const json = await webview.executeJavaScript(`(() => {
      const seen = new Set();
      const out = [];
      document.querySelectorAll('a[href]').forEach((a) => {
        const href = a.href;
        if (!/^https?:/i.test(href) || seen.has(href)) return;
        seen.add(href);
        out.push({ href, text: (a.textContent || '').replace(/\\s+/g, ' ').trim().slice(0, 140) });
      });
      return JSON.stringify(out);
    })()`);
    state.grabLinks = JSON.parse(json || '[]');
  } catch (err) {
    state.grabLinks = [];
  }
  renderGrabList();
  openModal('modalGrab');
});

function looksLikeFile(u) {
  return /\.(zip|rar|7z|tar|gz|bz2|xz|iso|exe|msi|msix|apk|dmg|deb|rpm|pdf|epub|docx?|xlsx?|pptx?|csv|txt|jpg|jpeg|png|gif|webp|mp4|mkv|webm|avi|mov|mp3|flac|wav|ogg|m4a|aac|torrent)(\?|#|$)/i.test(u);
}

function renderGrabList() {
  const box = $('#grabList');
  $('#grabHint').textContent = state.grabLinks.length
    ? `${state.grabLinks.length} lien(s) trouvé(s) — aucune limite d'import.`
    : 'Aucun lien trouvé sur cette page.';
  box.innerHTML = state.grabLinks.map((l, i) => `
    <label class="grab-row">
      <input type="checkbox" data-i="${i}" ${looksLikeFile(l.href) ? 'checked' : ''}>
      <span class="t">${esc(l.text || '(sans titre)')}</span>
      <span class="u" title="${esc(l.href)}">${esc(l.href)}</span>
    </label>
  `).join('');
}

function setGrabChecks(fn) {
  $$('#grabList input[type=checkbox]').forEach((cb) => {
    const l = state.grabLinks[Number(cb.dataset.i)];
    cb.checked = fn(l);
  });
}
$('#btnGrabAll').addEventListener('click', () => setGrabChecks(() => true));
$('#btnGrabNone').addEventListener('click', () => setGrabChecks(() => false));
$('#btnGrabFiles').addEventListener('click', () => setGrabChecks((l) => looksLikeFile(l.href)));

$('#btnGrabConfirm').addEventListener('click', async () => {
  const urls = $$('#grabList input[type=checkbox]')
    .filter((cb) => cb.checked)
    .map((cb) => state.grabLinks[Number(cb.dataset.i)].href);
  await addUrls(urls);
  closeModal('modalGrab');
});

// -------------------------------------------------------- presse-papiers

let snackTimer = null;
function showSnack(text, actionLabel, onAction) {
  $('#snackText').textContent = text;
  const btn = $('#snackAction');
  if (actionLabel) {
    btn.hidden = false;
    btn.textContent = actionLabel;
    btn.onclick = () => { hideSnack(); onAction && onAction(); };
  } else {
    btn.hidden = true;
  }
  $('#snack').hidden = false;
  clearTimeout(snackTimer);
  snackTimer = setTimeout(hideSnack, 8000);
}
function hideSnack() {
  $('#snack').hidden = true;
  state.clipboardUrl = null;
}
$('#snackClose').addEventListener('click', hideSnack);

// ----------------------------------------------------------- historique

function renderHistory() {
  const q = $('#historySearch').value.trim().toLowerCase();
  const items = state.snapshot.history.filter((h) =>
    !q || (h.filename || '').toLowerCase().includes(q) || (h.url || '').toLowerCase().includes(q)
  );
  const list = $('#historyList');
  const visible = new Set(items.map((h) => `${h.id}@${h.at}`));
  for (const [key, el] of state.historyRows) {
    if (!visible.has(key)) { el.remove(); state.historyRows.delete(key); }
  }
  for (const h of items) {
    const key = `${h.id}@${h.at}`;
    let el = state.historyRows.get(key);
    if (!el) {
      el = document.createElement('div');
      el.className = 'hist-item';
      el.innerHTML = `
        <div class="dl-icon">${iconFor(h.filename, h.url)}</div>
        <div class="dl-main">
          <div class="dl-name"></div>
          <div class="dl-sub"></div>
        </div>
        <span class="hist-size"></span>
        <div class="dl-actions"></div>
      `;
      state.historyRows.set(key, el);
      list.appendChild(el);
    }
    el.querySelector('.dl-name').textContent = h.filename || h.url;
    el.querySelector('.dl-name').title = h.url;
    el.querySelector('.dl-sub').textContent = `${fmtDate(h.at)} · ${h.path || h.dir || ''}`;
    el.querySelector('.hist-size').textContent = fmtBytes(h.size);
    const actions = el.querySelector('.dl-actions');
    actions.innerHTML = `
      <button class="btn small ghost" data-act="open" title="Ouvrir">📂</button>
      <button class="btn small ghost" data-act="reveal" title="Afficher">🔎</button>
      <button class="btn small ghost" data-act="redl" title="Retélécharger">↺</button>
    `;
    actions.onclick = async (e) => {
      const b = e.target.closest('button');
      if (!b) return;
      if (b.dataset.act === 'open') api.open(h.path || h.dir);
      else if (b.dataset.act === 'reveal') api.reveal(h.path || h.dir);
      else if (b.dataset.act === 'redl') addUrls([h.url]);
    };
  }
  $('#historyEmpty').hidden = items.length > 0;
}

$('#historySearch').addEventListener('input', renderHistory);

// ---------------------------------------------------------- paramètres

let settings = {};

async function loadSettings() {
  settings = await api.getSettings();
  applyTheme(settings.theme);
  $('#setDir').value = settings.downloadDir || '';
  $('#setSegments').value = settings.segments;
  $('#segVal').textContent = settings.segments;
  $('#setConcurrent').value = settings.maxConcurrent;
  $('#concVal').textContent = settings.maxConcurrent === 0 ? 'illimité' : settings.maxConcurrent;
  $('#setLimit').value = settings.speedLimitKbps;
  $('#limitVal').textContent = settings.speedLimitKbps === 0 ? 'illimitée' : settings.speedLimitKbps;
  $('#setRetries').value = settings.retries;
  $('#setClipboard').checked = !!settings.clipboard;
  $('#setNotifications').checked = !!settings.notifications;
  $('#setThemeDark').checked = settings.theme !== 'light';
}

async function saveSettings(partial) {
  const res = await api.setSettings(partial);
  if (res && res.ok) {
    settings = res.settings;
    applyTheme(settings.theme);
  }
}

$('#setSegments').addEventListener('input', (e) => {
  $('#segVal').textContent = e.target.value;
});
$('#setSegments').addEventListener('change', (e) => saveSettings({ segments: Number(e.target.value) }));

$('#setConcurrent').addEventListener('change', (e) => {
  const v = Math.max(0, Number(e.target.value) || 0);
  $('#concVal').textContent = v === 0 ? 'illimité' : v;
  saveSettings({ maxConcurrent: v });
});

$('#setLimit').addEventListener('change', (e) => {
  const v = Math.max(0, Number(e.target.value) || 0);
  $('#limitVal').textContent = v === 0 ? 'illimitée' : v;
  saveSettings({ speedLimitKbps: v });
});

$('#setRetries').addEventListener('change', (e) => {
  saveSettings({ retries: Math.max(0, Math.min(50, Number(e.target.value) || 0)) });
});

$('#setClipboard').addEventListener('change', (e) => saveSettings({ clipboard: e.target.checked }));
$('#setNotifications').addEventListener('change', (e) => saveSettings({ notifications: e.target.checked }));
$('#setThemeDark').addEventListener('change', (e) => {
  const theme = e.target.checked ? 'dark' : 'light';
  applyTheme(theme);
  saveSettings({ theme });
});

$('#btnPickDir').addEventListener('click', async () => {
  const dir = await api.pickDir();
  if (dir) {
    $('#setDir').value = dir;
    await saveSettings({ downloadDir: dir });
  }
});

$('#btnOpenState').addEventListener('click', async () => {
  if (settings.downloadDir) await api.open(settings.downloadDir);
});

// ------------------------------------------------------- glisser-déposer

window.addEventListener('dragover', (e) => e.preventDefault());
window.addEventListener('drop', async (e) => {
  e.preventDefault();
  const text = (e.dataTransfer.getData('text/uri-list') || e.dataTransfer.getData('text/plain') || '').trim();
  if (text) {
    const lines = text.split(/\r?\n/).filter((l) => /^https?:/i.test(l.trim()));
    if (lines.length) await addUrls(lines);
  }
});

// ------------------------------------------------------------ clavier

window.addEventListener('keydown', (e) => {
  if (e.ctrlKey && e.key.toLowerCase() === 'u') {
    e.preventDefault();
    switchTab('downloads');
    $('#quickUrl').focus();
    $('#quickUrl').select();
  }
  if (e.key === 'Escape') {
    $$('.modal').forEach((m) => { m.hidden = true; });
    hideSnack();
  }
});

// ---------------------------------------------------------- mise à jour

function applySnapshot(snap) {
  if (!snap) return;
  state.snapshot = snap;
  renderList();
  if (state.tab === 'history') renderHistory();

  $('#globalSpeed').textContent = fmtSpeed(snap.globalSpeed);
  const c = snap.counts;
  $('#globalCounts').textContent = c.active
    ? `${c.active} en cours · ${c.queued} en attente · ${c.total} au total`
    : `${c.total} au total`;

  const badge = $('#badgeDownloads');
  if (c.active + c.queued > 0) {
    badge.hidden = false;
    badge.textContent = c.active + c.queued;
  } else {
    badge.hidden = true;
  }

  $('#statusLeft').textContent = c.active
    ? `${c.active} téléchargement(s) en cours · ${c.queued} en attente`
    : 'Prêt';
  $('#statusRight').textContent = `${fmtSpeed(snap.globalSpeed)} · ${snap.settings.downloadDir || ''}`;
}

// --------------------------------------------------------- démarrage

async function init() {
  const info = await api.appInfo();
  $('#aboutVersion').textContent = info.version;

  await loadSettings();
  applySnapshot(await api.snapshot());

  api.onUpdate((snap) => applySnapshot(snap));
  api.onClipboard((url) => {
    state.clipboardUrl = url;
    showSnack(`URL détectée : ${url}`, 'Télécharger', () => addUrls([url]));
  });
  api.onFocusTab((tab) => switchTab(tab));

  setInterval(async () => {
    if (state.tab === 'history') applySnapshot(await api.snapshot());
  }, 5000);
}

init().catch((err) => {
  console.error(err);
  showSnack(`Erreur d'initialisation : ${err.message}`, null);
});
