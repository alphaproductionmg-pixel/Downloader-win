/* 1DM Win — interface */
"use strict";

const $ = (sel) => document.querySelector(sel);

const STATUS_LABELS = {
  queued: "En attente",
  downloading: "Téléchargement…",
  paused: "En pause",
  completed: "Terminé",
  error: "Erreur",
};

const CATEGORY_ICONS = {
  video: "🎬", audio: "🎵", image: "🖼️", archive: "📦",
  document: "📄", program: "🖥️", other: "📁",
};

const state = {
  downloads: [],
  settings: {},
  counts: {},
  total_speed: 0,
  download_dir: "",
  app: { name: "1DM Win", version: "" },
};

let currentTab = "active";
let searchQuery = "";
const prevStatus = new Map();   // pour les notifications

/* ================================================================ */
/* Formatage                                                        */
/* ================================================================ */
function fmtSize(n) {
  if (n === null || n === undefined) return "—";
  n = Number(n);
  const units = ["o", "Ko", "Mo", "Go", "To"];
  let i = 0;
  while (Math.abs(n) >= 1024 && i < units.length - 1) { n /= 1024; i++; }
  return i === 0 ? `${n} ${units[i]}` : `${n.toFixed(1)} ${units[i]}`;
}

function fmtSpeed(n) {
  if (!n) return "—";
  return `${fmtSize(n)}/s`;
}

function fmtEta(s) {
  if (s === null || s === undefined || !isFinite(s) || s < 0) return "—";
  s = Math.round(s);
  if (s < 60) return `${s} s`;
  if (s < 3600) return `${Math.floor(s / 60)} min ${String(s % 60).padStart(2, "0")} s`;
  const h = Math.floor(s / 3600);
  if (h < 24) return `${h} h ${String(Math.floor((s % 3600) / 60)).padStart(2, "0")} min`;
  return `${Math.floor(h / 24)} j ${h % 24} h`;
}

/* ================================================================ */
/* API                                                              */
/* ================================================================ */
async function api(path, options = {}) {
  const res = await fetch(path, {
    headers: { "Content-Type": "application/json" },
    ...options,
  });
  let data = null;
  try { data = await res.json(); } catch (_) { /* vide */ }
  if (!res.ok) {
    throw new Error((data && data.error) || `Erreur HTTP ${res.status}`);
  }
  return data;
}

function toast(message, kind = "") {
  const el = document.createElement("div");
  el.className = `toast ${kind}`;
  el.textContent = message;
  $("#toasts").appendChild(el);
  setTimeout(() => {
    el.style.opacity = "0";
    el.style.transition = "opacity .3s";
    setTimeout(() => el.remove(), 320);
  }, 3200);
}

/* ================================================================ */
/* Modal de confirmation                                            */
/* ================================================================ */
function confirmModal(title, text, buttons) {
  return new Promise((resolve) => {
    const backdrop = $("#modal");
    $("#modal-title").textContent = title;
    $("#modal-text").textContent = text || "";
    const actions = $("#modal-actions");
    actions.innerHTML = "";
    const close = (value) => {
      backdrop.hidden = true;
      resolve(value);
    };
    for (const b of buttons) {
      const btn = document.createElement("button");
      btn.className = `btn ${b.class || "ghost"}`;
      btn.textContent = b.label;
      btn.onclick = () => close(b.value);
      actions.appendChild(btn);
    }
    backdrop.hidden = false;
    backdrop.onclick = (e) => { if (e.target === backdrop) close(null); };
  });
}

/* ================================================================ */
/* Rendu des cartes                                                 */
/* ================================================================ */
function matchesSearch(t) {
  if (!searchQuery) return true;
  const q = searchQuery.toLowerCase();
  return (t.filename || "").toLowerCase().includes(q)
      || (t.url || "").toLowerCase().includes(q);
}

function createCard(t) {
  const el = document.createElement("article");
  el.className = "card";
  el.dataset.id = t.id;
  el.innerHTML = `
    <div class="card-icon">📁</div>
    <div class="card-main">
      <div class="card-title">
        <span class="name"></span>
        <span class="status-tag"></span>
      </div>
      <div class="card-url"></div>
    </div>
    <div class="card-actions"></div>
    <div class="progress"><i></i></div>
    <div class="card-meta"></div>
  `;
  return el;
}

function button(action, icon, title, cls = "") {
  return `<button class="act ${cls}" data-action="${action}" title="${title}">${icon}</button>`;
}

function updateCard(el, t) {
  const status = t.status;
  el.className = `card st-${status}`;
  el.querySelector(".card-icon").textContent =
    CATEGORY_ICONS[t.category] || CATEGORY_ICONS.other;

  const name = el.querySelector(".name");
  const fullName = t.filename || t.url;
  name.textContent = fullName;
  name.title = fullName;

  const tag = el.querySelector(".status-tag");
  tag.className = `status-tag status-${status}`;
  tag.textContent = STATUS_LABELS[status] || status;

  const urlEl = el.querySelector(".card-url");
  if (urlEl.textContent !== t.url) {
    urlEl.textContent = t.url;
    urlEl.title = t.url;
  }

  // Barre de progression
  const bar = el.querySelector(".progress > i");
  const pct = status === "completed" ? 100 : (t.progress || 0);
  bar.style.width = `${pct}%`;

  // Méta
  const meta = el.querySelector(".card-meta");
  const parts = [];
  if (status === "completed") {
    parts.push(`<b>${fmtSize(t.size ?? t.downloaded)}</b>`);
    if (t.finished_at) {
      parts.push(`terminé le ${new Date(t.finished_at * 1000).toLocaleString("fr-FR")}`);
    }
  } else if (status === "error") {
    parts.push(`<span class="err">${escapeHtml(t.error || "Erreur inconnue")}</span>`);
    if (t.size) parts.push(`${fmtSize(t.downloaded)} / ${fmtSize(t.size)}`);
  } else {
    if (t.size) {
      parts.push(`<b>${fmtSize(t.downloaded)}</b> / ${fmtSize(t.size)} (${pct.toFixed(0)} %)`);
    } else {
      parts.push(`<b>${fmtSize(t.downloaded)}</b> téléchargés`);
    }
    if (status === "downloading") {
      parts.push(`⚡ ${fmtSpeed(t.speed)}`);
      if (t.eta != null) parts.push(`⏱ reste ${fmtEta(t.eta)}`);
    }
    if (t.status === "queued") parts.push("dans la file d'attente");
  }
  if (t.connections > 1 && status !== "completed") {
    parts.push(`<span class="pill-mini">🔗 ×${t.connections}</span>`);
  }
  if (t.retries > 0 && status !== "completed") {
    parts.push(`<span class="pill-mini">↻ essai ${t.retries}</span>`);
  }
  meta.innerHTML = parts.join("");

  // Actions
  const actions = el.querySelector(".card-actions");
  const html = [];
  if (status === "downloading" || status === "queued") {
    html.push(button("pause", "⏸", "Mettre en pause"));
    html.push(button("cancel", "✖", "Annuler", "danger"));
  } else if (status === "paused") {
    html.push(button("resume", "▶", "Reprendre", "ok"));
    html.push(button("cancel", "✖", "Annuler", "danger"));
  } else if (status === "error") {
    html.push(button("retry", "↻", "Réessayer", "ok"));
    html.push(button("remove", "🗑", "Retirer de la liste", "danger"));
  } else if (status === "completed") {
    html.push(button("folder", "📂", "Ouvrir le dossier", "ok"));
    html.push(button("remove", "🗑", "Retirer de la liste", "danger"));
  }
  const desired = html.join("");
  if (actions.dataset.sig !== desired) {
    actions.innerHTML = desired;
    actions.dataset.sig = desired;
  }
}

function renderList(container, tasks) {
  const seen = new Set();
  tasks.forEach((t, index) => {
    let el = container.querySelector(`[data-id="${t.id}"]`);
    if (!el) {
      el = createCard(t);
      container.appendChild(el);
    }
    updateCard(el, t);
    seen.add(t.id);
    // Réordonne si nécessaire
    const current = container.children[index];
    if (current !== el) {
      container.insertBefore(el, current || null);
    }
  });
  // Supprime les cartes disparues
  for (const child of [...container.children]) {
    if (child.dataset.id && !seen.has(child.dataset.id)) child.remove();
  }
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  }[c]));
}

/* ================================================================ */
/* Notifications                                                    */
/* ================================================================ */
function notify(title, body) {
  if (!("Notification" in window)) return;
  if (Notification.permission === "granted") {
    new Notification(title, { body, tag: "dlw-" + title });
  }
}

function notifyChanges(list) {
  if (!state.settings.notifications) return;
  const alive = new Set();
  for (const t of list) {
    alive.add(t.id);
    const prev = prevStatus.get(t.id);
    if (prev && prev !== t.status) {
      if (t.status === "completed") {
        notify("✅ Téléchargement terminé", t.filename || t.url);
      } else if (t.status === "error" && t.error !== "Annulé") {
        notify("⚠️ Téléchargement en erreur", `${t.filename || t.url} — ${t.error}`);
      }
    }
    prevStatus.set(t.id, t.status);
  }
  for (const id of [...prevStatus.keys()]) {
    if (!alive.has(id)) prevStatus.delete(id);
  }
}

/* ================================================================ */
/* Rendu global                                                     */
/* ================================================================ */
function render() {
  const all = state.downloads;
  const active = all.filter((t) => t.status !== "completed");
  const history = all.filter((t) => t.status === "completed");

  $("#count-active").textContent = active.length;
  $("#count-history").textContent = history.length;

  const visibleActive = active.filter(matchesSearch);
  const visibleHistory = history.filter(matchesSearch);
  renderList($("#list-active"), visibleActive);
  renderList($("#list-history"), visibleHistory);

  $("#empty-active").classList.toggle("show", visibleActive.length === 0);
  $("#empty-history").classList.toggle("show", visibleHistory.length === 0);

  $("#global-speed").textContent = fmtSpeed(state.total_speed);
  $("#foot-active").textContent = `${state.counts.downloading || 0} en cours`;
  $("#foot-queued").textContent = `${state.counts.queued || 0} en attente`;
  $("#foot-speed").textContent = fmtSpeed(state.total_speed);
  const dir = state.download_dir || "";
  $("#foot-dir").textContent = dir;
  $("#foot-dir").title = dir;

  const ver = state.app.version ? `v${state.app.version}` : "";
  $("#app-version").textContent = `${state.app.name || "1DM Win"} ${ver}`;

  notifyChanges(all);
}

async function refresh() {
  try {
    const data = await api("/api/state");
    Object.assign(state, data);
    render();
  } catch (err) {
    // Silencieux : le prochain poll réessaiera.
  }
}

/* ================================================================ */
/* Actions                                                          */
/* ================================================================ */
async function addDownloads() {
  const input = $("#url-input");
  const text = input.value.trim();
  if (!text) {
    toast("Collez d'abord une URL.", "err");
    input.focus();
    return;
  }
  try {
    const res = await api("/api/downloads", {
      method: "POST",
      body: JSON.stringify({ urls: text }),
    });
    const n = res.created.length;
    if (n > 0) {
      toast(`${n} téléchargement${n > 1 ? "s" : ""} ajouté${n > 1 ? "s" : ""}.`, "ok");
      input.value = "";
      autoGrow(input);
      if (state.settings.notifications
          && "Notification" in window
          && Notification.permission === "default") {
        Notification.requestPermission();
      }
    }
    for (const e of res.errors || []) toast(e.error, "err");
    await refresh();
  } catch (err) {
    toast(err.message, "err");
  }
}

async function cardAction(taskId, action) {
  const task = state.downloads.find((t) => t.id === taskId);
  try {
    if (action === "remove") {
      const label = task ? (task.filename || task.url) : "ce fichier";
      const choice = await confirmModal(
        "Retirer le téléchargement",
        `« ${label} »`,
        [
          { label: "Retirer (garder le fichier)", value: "list", class: "ghost" },
          { label: "Supprimer le fichier", value: "file", class: "danger" },
          { label: "Annuler", value: null, class: "ghost" },
        ],
      );
      if (!choice) return;
      await api(`/api/downloads/${taskId}/remove`, {
        method: "POST",
        body: JSON.stringify({ delete_file: choice === "file" }),
      });
      toast("Élément retiré.");
    } else if (action === "folder") {
      await api("/api/open-folder", {
        method: "POST",
        body: JSON.stringify({ path: task ? task.directory : "" }),
      });
    } else if (action === "cancel") {
      const label = task ? (task.filename || task.url) : "ce fichier";
      const ok = await confirmModal(
        "Annuler le téléchargement ?",
        `« ${label} » — le fichier partiel sera supprimé.`,
        [
          { label: "Annuler le téléchargement", value: "yes", class: "danger" },
          { label: "Non", value: null, class: "ghost" },
        ],
      );
      if (!ok) return;
      await api(`/api/downloads/${taskId}/cancel`, { method: "POST" });
    } else {
      await api(`/api/downloads/${taskId}/${action}`, { method: "POST" });
    }
    await refresh();
  } catch (err) {
    toast(err.message, "err");
  }
}

async function openDir() {
  try {
    await api("/api/open-folder", {
      method: "POST",
      body: JSON.stringify({ path: state.download_dir || "" }),
    });
  } catch (err) {
    toast(err.message, "err");
  }
}

/* ================================================================ */
/* Paramètres                                                       */
/* ================================================================ */
function hydrateSettings() {
  const s = state.settings;
  $("#set-download-dir").value = s.download_dir || "";
  $("#set-max-concurrent").value = s.max_concurrent ?? 3;
  $("#set-connections").value = s.connections_per_download ?? 8;
  $("#set-speed-limit").value = s.speed_limit_kbps ?? 0;
  $("#set-retries").value = s.max_retries ?? 2;
  $("#set-auto-resume").checked = !!s.auto_resume_on_start;
  $("#set-notifications").checked = !!s.notifications;
}

async function saveSettings() {
  const payload = {
    download_dir: $("#set-download-dir").value.trim(),
    max_concurrent: Number($("#set-max-concurrent").value),
    connections_per_download: Number($("#set-connections").value),
    speed_limit_kbps: Number($("#set-speed-limit").value),
    max_retries: Number($("#set-retries").value),
    auto_resume_on_start: $("#set-auto-resume").checked,
    notifications: $("#set-notifications").checked,
  };
  try {
    const settings = await api("/api/settings", {
      method: "POST",
      body: JSON.stringify(payload),
    });
    state.settings = settings;
    if (payload.notifications
        && "Notification" in window
        && Notification.permission === "default") {
      Notification.requestPermission();
    }
    toast("Paramètres enregistrés.", "ok");
    await refresh();
  } catch (err) {
    toast(err.message, "err");
  }
}

/* ================================================================ */
/* Divers                                                            */
/* ================================================================ */
function autoGrow(textarea) {
  textarea.style.height = "auto";
  textarea.style.height = Math.min(textarea.scrollHeight, 140) + "px";
}

function switchTab(name) {
  currentTab = name;
  for (const tab of document.querySelectorAll(".tab")) {
    tab.classList.toggle("active", tab.dataset.tab === name);
  }
  $("#tab-active").hidden = name !== "active";
  $("#tab-history").hidden = name !== "history";
  $("#tab-settings").hidden = name !== "settings";
  $("#search").style.display = name === "settings" ? "none" : "";
  if (name === "settings") hydrateSettings();
}

/* ================================================================ */
/* Écouteurs                                                         */
/* ================================================================ */
function bindEvents() {
  const input = $("#url-input");
  input.addEventListener("input", () => autoGrow(input));
  input.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      addDownloads();
    }
  });

  $("#btn-add").addEventListener("click", addDownloads);

  $("#btn-paste").addEventListener("click", async () => {
    try {
      const text = await navigator.clipboard.readText();
      if (!text) return toast("Le presse-papiers est vide.", "err");
      input.value = text;
      autoGrow(input);
      input.focus();
    } catch (_) {
      toast("Accès au presse-papiers refusé. Utilisez Ctrl+V.", "err");
      input.focus();
    }
  });

  // Délégation des actions sur les cartes
  for (const listId of ["list-active", "list-history"]) {
    document.getElementById(listId).addEventListener("click", (e) => {
      const btn = e.target.closest("[data-action]");
      if (!btn) return;
      const card = btn.closest("[data-id]");
      if (!card) return;
      cardAction(card.dataset.id, btn.dataset.action);
    });
  }

  for (const tab of document.querySelectorAll(".tab")) {
    tab.addEventListener("click", () => switchTab(tab.dataset.tab));
  }

  $("#search").addEventListener("input", (e) => {
    searchQuery = e.target.value.trim();
    render();
  });

  $("#btn-pause-all").addEventListener("click", async () => {
    try { await api("/api/queue/pause_all", { method: "POST" }); await refresh(); }
    catch (err) { toast(err.message, "err"); }
  });
  $("#btn-resume-all").addEventListener("click", async () => {
    try { await api("/api/queue/resume_all", { method: "POST" }); await refresh(); }
    catch (err) { toast(err.message, "err"); }
  });
  $("#btn-open-dir").addEventListener("click", openDir);
  $("#btn-open-dir-2").addEventListener("click", openDir);
  $("#btn-save-settings").addEventListener("click", saveSettings);

  // Désactiver l'onglet recherche dans les paramètres
  const style = document.createElement("style");
  style.textContent = "#tab-settings ~ * {}";
  document.head.appendChild(style);
}

/* ================================================================ */
/* Démarrage                                                        */
/* ================================================================ */
bindEvents();
switchTab("active");
refresh();
setInterval(refresh, 800);
