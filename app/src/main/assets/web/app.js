/* UserSend web app — runs entirely in the browser, no internet required. */
'use strict';

const SESSION_KEY = 'usersend_session';

let sessionToken = '';
try { sessionToken = sessionStorage.getItem(SESSION_KEY) || ''; } catch (_) { sessionToken = ''; }

let paired = false;
let me = null;          // this browser's session info ({ id, label, ip, connectedAt })
let challenge = null;   // { challengeId, options: ['123', ...] }
let blocked = false;    // true after 3 wrong picks (unblocked in the phone's Settings)

/* ------------------------------ session / fetch helpers ------------------------------ */

function saveSession(token) {
  sessionToken = token || '';
  try {
    if (sessionToken) sessionStorage.setItem(SESSION_KEY, sessionToken);
    else sessionStorage.removeItem(SESSION_KEY);
  } catch (_) { /* storage may be blocked in private mode */ }
}

class UnauthorizedError extends Error {
  constructor() {
    super('Not paired');
    this.name = 'UnauthorizedError';
  }
}

function apiHeaders(extra) {
  const h = Object.assign({}, extra || {});
  if (sessionToken) h['X-UserSend-Session'] = sessionToken;
  return h;
}

async function apiFetch(url, opts) {
  const o = Object.assign({ credentials: 'same-origin' }, opts || {});
  o.headers = apiHeaders(o.headers);
  return fetch(url, o);
}

async function getJSON(url) {
  const res = await apiFetch(url);
  if (res.status === 403) throw new UnauthorizedError();
  if (!res.ok) throw new Error('HTTP ' + res.status);
  return res.json();
}

/* ------------------------------ pure helpers ------------------------------ */

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
  }[c]));
}

function formatBytes(bytes) {
  if (bytes == null || bytes < 0) return 'unknown size';
  if (bytes < 1024) return bytes + ' B';
  const units = ['KB', 'MB', 'GB', 'TB'];
  let v = bytes / 1024, u = 0;
  while (v >= 1024 && u < units.length - 1) { v /= 1024; u++; }
  return v.toFixed(1) + ' ' + units[u];
}

function timeAgo(ts, now) {
  const ref = now == null ? Date.now() : now;
  const s = Math.max(0, Math.round((ref - ts) / 1000));
  if (s < 5) return 'just now';
  if (s < 60) return s + 's ago';
  const m = Math.floor(s / 60);
  if (m < 60) return m + 'm ago';
  const h = Math.floor(m / 60);
  if (h < 24) return h + 'h ago';
  return Math.floor(h / 24) + 'd ago';
}

function formatClock(ts) {
  const d = new Date(ts);
  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  return hh + ':' + mm;
}

function activityIcon(kind) {
  const icons = {
    pair: '🔗', failed: '⚠️', revoke: '🚫', disconnect: '👋',
    upload: '📤', download: '📥', stream: '▶️', remove: '🗑️',
  };
  return icons[kind] || '•';
}

function deviceEmoji(label) {
  const l = String(label || '');
  if (l.indexOf('Android') >= 0 || l.indexOf('iOS') >= 0) return '📱';
  if (l === 'curl' || l === 'okhttp' || l === 'Android app') return '💻';
  return '🖥️';
}

/* ------------------------------ icon / kind helpers ------------------------------ */

function kindOf(mime, name) {
  const m = mime || '';
  const ext = (name || '').split('.').pop().toLowerCase();
  if (m.startsWith('image/')) return 'image';
  if (m.startsWith('video/') || ['mkv', 'mov', 'avi', 'webm', 'mp4'].includes(ext)) return 'video';
  if (m.startsWith('audio/') || ['mp3', 'wav', 'ogg', 'm4a', 'flac'].includes(ext)) return 'audio';
  if (m.startsWith('text/')) return 'text';
  if (['zip', 'rar', '7z', 'tar', 'gz'].includes(ext)) return 'archive';
  return 'file';
}

function iconFor(kind) {
  switch (kind) {
    case 'image': return '🖼️';
    case 'video': return '🎬';
    case 'audio': return '🎵';
    case 'archive': return '🗜️';
    default: return '📄';
  }
}

function canPreview(kind) {
  return kind === 'image' || kind === 'video' || kind === 'audio';
}

/* ------------------------------ pairing ------------------------------ */

const pairScreen = document.getElementById('pair-screen');
const pairCard = document.getElementById('pair-card');
const pairAttempts = document.getElementById('pair-attempts');
const appEl = document.getElementById('app');
const pairOptions = document.getElementById('pair-options');
const pairMsg = document.getElementById('pair-msg');
const pairDevice = document.getElementById('pair-device');
const logoutBtn = document.getElementById('logout');
let attemptsLeft = 3;

function setPairMessage(text, kind) {
  pairMsg.textContent = text;
  pairMsg.className = 'pair-msg ' + (kind || 'error');
  pairMsg.classList.remove('hidden');
}

function hidePairMessage() {
  pairMsg.textContent = '';
  pairMsg.className = 'pair-msg hidden';
}

function setPairBusy(busy) {
  pairOptions.querySelectorAll('button').forEach((b) => {
    b.disabled = busy || blocked;
  });
}

function renderAttempts(left) {
  attemptsLeft = Math.max(0, Math.min(3, left));
  pairAttempts.querySelectorAll('.attempt-dot').forEach((dot, i) => {
    dot.classList.toggle('used', i >= attemptsLeft && !blocked);
    dot.classList.toggle('blocked', blocked);
  });
}

function setBlocked(message) {
  blocked = true;
  pairCard.classList.add('blocked');
  renderAttempts(0);
  setPairMessage(
    message || 'Blocked after 3 wrong numbers. Unblock this browser in UserSend → Settings on the sender\'s phone, then reload.',
    'error',
  );
  setPairBusy(false);
}

function renderOptions() {
  pairOptions.innerHTML = '';
  if (!challenge) return;
  for (const option of challenge.options) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'pair-option';
    btn.textContent = option;
    btn.addEventListener('click', () => submitChoice(option));
    pairOptions.append(btn);
  }
  setPairBusy(false);
}

async function loadChallenge() {
  try {
    const res = await fetch('/api/auth/challenge', { credentials: 'same-origin' });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    const data = await res.json();
    challenge = { challengeId: data.challengeId, options: data.options || [] };
    pairDevice.textContent = data.device || 'the sender';
    blocked = !!data.blocked;
    renderOptions();
    renderAttempts(blocked ? 0 : 3);
    if (blocked) setBlocked();
  } catch (e) {
    setPairMessage('Could not reach the sender: ' + e.message, 'error');
  }
}

function showPairing(message, kind) {
  paired = false;
  blocked = false;
  pairCard.classList.remove('blocked');
  renderAttempts(3);
  appEl.classList.add('hidden');
  logoutBtn.classList.add('hidden');
  pairScreen.classList.remove('hidden');
  lastFilesSig = '';
  lastHostsSig = '';
  lastActivitySig = '';
  if (message) setPairMessage(message, kind || 'error');
  else hidePairMessage();
  loadChallenge();
}

function showApp(you) {
  paired = true;
  if (you) me = you;
  pairScreen.classList.add('hidden');
  appEl.classList.remove('hidden');
  logoutBtn.classList.remove('hidden');
  lastFilesSig = '';
  lastHostsSig = '';
  lastActivitySig = '';
  refreshAll();
}

function onSessionLost(message) {
  if (!paired) return;
  saveSession('');
  me = null;
  showPairing(
    message || "Your session ended. Pick the highlighted number on the sender's phone to reconnect.",
    'info',
  );
}

async function submitChoice(choice) {
  if (!challenge || blocked) return;
  setPairBusy(true);
  try {
    const res = await fetch('/api/auth/pair', {
      method: 'POST',
      credentials: 'same-origin',
      headers: apiHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({ challengeId: challenge.challengeId, choice: String(choice) }),
    });
    const data = await res.json().catch(() => ({}));
    if (res.ok && data.ok) {
      saveSession(data.session || '');
      hidePairMessage();
      showApp(data.you || null);
      return;
    }
    if (data.challengeId && data.options) {
      challenge = { challengeId: data.challengeId, options: data.options };
      renderOptions();
    }
    if (data.blocked) {
      setBlocked();
    } else if (res.status === 401) {
      const left = data.attemptsLeft;
      renderAttempts(left == null ? attemptsLeft - 1 : left);
      setPairMessage(
        "Wrong number — the code just changed. Look at the sender's phone and tap the highlighted one." +
        (left ? ' ' + left + ' attempt' + (left === 1 ? '' : 's') + ' left.' : ''),
        'error',
      );
    } else if (res.status === 409) {
      setPairMessage("The code changed. Check the sender's phone and tap the highlighted number.", 'info');
    } else if (res.status === 429) {
      setBlocked(data.error);
    } else {
      setPairMessage(data.error || ('Pairing failed (HTTP ' + res.status + ')'), 'error');
    }
  } catch (e) {
    setPairMessage('Connection problem: ' + e.message, 'error');
  } finally {
    setPairBusy(false);
  }
}

async function fetchStatus() {
  const res = await apiFetch('/api/auth/status');
  if (!res.ok) throw new Error('HTTP ' + res.status);
  return res.json();
}

async function boot() {
  try {
    let data = await fetchStatus();
    if (!data.paired && sessionToken) {
      // Stored token is stale; the cookie (if any) may still be valid.
      saveSession('');
      data = await fetchStatus();
    }
    document.getElementById('device').textContent = data.device || '';
    if (data.paired) {
      me = data.you || null;
      showApp(me);
    } else {
      showPairing();
    }
  } catch (e) {
    showPairing('Could not reach the sender: ' + e.message, 'error');
  }
}

/* ------------------------------ files tab ------------------------------ */

const fileList = document.getElementById('file-list');
const emptyEl = document.getElementById('empty');
const filesError = document.getElementById('files-error');
let lastFilesSig = '';

function handleLoadError(e, el, prefix) {
  if (e instanceof UnauthorizedError) {
    onSessionLost();
    return;
  }
  el.textContent = prefix + ': ' + e.message;
  el.classList.remove('hidden');
}

async function loadFiles() {
  if (!paired) return;
  try {
    const data = await getJSON('/api/files');
    const items = data.items || [];
    document.getElementById('device').textContent = data.device || '';
    emptyEl.classList.toggle('hidden', items.length > 0);
    filesError.classList.add('hidden');
    const sig = JSON.stringify(items);
    if (sig === lastFilesSig) return;
    lastFilesSig = sig;
    fileList.innerHTML = '';
    for (const f of items) {
      const kind = kindOf(f.mime, f.name);
      const li = document.createElement('li');
      li.className = 'file-item';

      const icon = document.createElement('div');
      icon.className = 'file-icon';
      icon.textContent = iconFor(kind);

      const meta = document.createElement('div');
      meta.className = 'file-meta';
      const name = document.createElement('div');
      name.className = 'file-name';
      name.textContent = f.name;
      const size = document.createElement('div');
      size.className = 'file-size';
      size.textContent = formatBytes(f.size);
      meta.append(name, size);

      const actions = document.createElement('div');
      actions.className = 'file-actions';

      if (canPreview(kind)) {
        const previewBtn = document.createElement('button');
        previewBtn.className = 'btn ghosty';
        previewBtn.textContent = 'Preview';
        previewBtn.addEventListener('click', () => openPreview(f, kind));
        actions.append(previewBtn);
      }

      const dl = document.createElement('a');
      dl.className = 'btn';
      dl.textContent = 'Download';
      dl.href = '/f/' + encodeURIComponent(f.id);
      dl.download = f.name;
      actions.append(dl);

      li.append(icon, meta, actions);
      fileList.append(li);
    }
  } catch (e) {
    handleLoadError(e, filesError, 'Could not load files');
  }
}

/* ------------------------------ preview modal ------------------------------ */

const modal = document.getElementById('modal');
const modalTitle = document.getElementById('modal-title');
const modalBody = document.getElementById('modal-body');
const modalClose = document.getElementById('modal-close');

/** Pauses and detaches any media element so playback really stops everywhere. */
function stopMedia() {
  modalBody.querySelectorAll('video, audio').forEach((m) => {
    try { m.pause(); } catch (_) { /* already detached */ }
    m.removeAttribute('src');
    try { m.load(); } catch (_) { /* not supported */ }
  });
}

function closePreview() {
  stopMedia();
  modalBody.innerHTML = '';
  modal.classList.add('hidden');
}

function openPreview(f, kind) {
  stopMedia();
  modalBody.innerHTML = '';
  modalTitle.textContent = f.name;
  const src = '/stream/' + encodeURIComponent(f.id);
  const hint = document.createElement('p');
  hint.className = 'hint';
  hint.textContent = 'Streaming from the sender over your local network.';

  let el;
  if (kind === 'image') {
    el = document.createElement('img');
    el.src = src;
    el.alt = f.name;
  } else if (kind === 'video') {
    el = document.createElement('video');
    el.src = src;
    el.controls = true;
    el.autoplay = true;
    el.playsInline = true;
    el.setAttribute('playsinline', '');
    el.preload = 'metadata';
  } else {
    el = document.createElement('audio');
    el.src = src;
    el.controls = true;
    el.autoplay = true;
    el.preload = 'metadata';
  }
  // Codec/container unsupported, or the stream was refused → tell the user what to do.
  el.addEventListener('error', () => {
    hint.textContent = 'This file could not be played here. Download it and open it in a media app.';
    hint.style.color = 'var(--err)';
  });
  modalBody.append(el, hint);
  modal.classList.remove('hidden');
}

modalClose.addEventListener('click', closePreview);
modal.addEventListener('click', (e) => {
  if (e.target === modal) closePreview();
});
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && !modal.classList.contains('hidden')) closePreview();
});

/* ------------------------------ upload tab ------------------------------ */

const dropzone = document.getElementById('dropzone');
const fileInput = document.getElementById('file-input');
const progressList = document.getElementById('progress-list');

dropzone.addEventListener('click', () => fileInput.click());
fileInput.addEventListener('change', () => {
  uploadFiles([...fileInput.files]);
  fileInput.value = '';
});

['dragover', 'dragenter'].forEach((ev) =>
  dropzone.addEventListener(ev, (e) => {
    e.preventDefault();
    dropzone.classList.add('dragover');
  }),
);
['dragleave', 'drop'].forEach((ev) =>
  dropzone.addEventListener(ev, (e) => {
    e.preventDefault();
    dropzone.classList.remove('dragover');
  }),
);
dropzone.addEventListener('drop', (e) => {
  const files = [...e.dataTransfer.files];
  if (files.length) uploadFiles(files);
});

function uploadFiles(files) {
  for (const file of files) {
    const item = document.createElement('li');
    item.className = 'progress-item';

    const top = document.createElement('div');
    top.className = 'progress-top';
    const name = document.createElement('span');
    name.className = 'pname';
    name.textContent = file.name;
    const pct = document.createElement('span');
    pct.className = 'pct';
    pct.textContent = '0%';
    top.append(name, pct);

    const barWrap = document.createElement('div');
    barWrap.className = 'progress-bar';
    const fill = document.createElement('div');
    fill.className = 'progress-fill';
    barWrap.append(fill);

    item.append(top, barWrap);
    progressList.prepend(item);

    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/api/upload');
    if (sessionToken) xhr.setRequestHeader('X-UserSend-Session', sessionToken);
    xhr.upload.addEventListener('progress', (e) => {
      if (e.lengthComputable) {
        const percent = Math.round((e.loaded / e.total) * 100);
        fill.style.width = percent + '%';
        pct.textContent = percent + '%';
      }
    });
    xhr.addEventListener('load', () => {
      if (xhr.status >= 200 && xhr.status < 300) {
        item.classList.add('done');
        fill.style.width = '100%';
        pct.textContent = 'done ✓';
        loadActivity();
      } else if (xhr.status === 403) {
        item.classList.add('done');
        fill.style.background = 'var(--err)';
        let info = null;
        try { info = JSON.parse(xhr.responseText); } catch (e) { /* non-JSON body */ }
        if (info && info.paused) {
          // Still paired — the phone just paused uploads (Quick Save is off).
          pct.textContent = 'paused';
          item.title = info.error || 'Uploads are paused by the phone';
        } else {
          pct.textContent = 'not paired';
          onSessionLost();
        }
      } else {
        item.classList.add('done');
        fill.style.background = 'var(--err)';
        pct.textContent = 'failed';
      }
    });
    xhr.addEventListener('error', () => {
      item.classList.add('done');
      fill.style.background = 'var(--err)';
      pct.textContent = 'failed';
    });

    const fd = new FormData();
    fd.append('file', file, file.name);
    xhr.send(fd);
  }
}

/* ------------------------------ hosts tab ------------------------------ */

const hostList = document.getElementById('host-list');
const hostsError = document.getElementById('hosts-error');
const hostsCount = document.getElementById('hosts-count');
let lastHostsSig = '';

function renderHosts(items) {
  hostList.innerHTML = '';
  for (const h of items) {
    const li = document.createElement('li');
    li.className = 'host-item' + (h.current ? ' current' : '');

    const avatar = document.createElement('div');
    avatar.className = 'host-avatar';
    avatar.textContent = deviceEmoji(h.deviceModel || h.alias || '');

    const meta = document.createElement('div');
    meta.className = 'host-meta';
    const nameRow = document.createElement('div');
    nameRow.className = 'host-name-row';
    const name = document.createElement('span');
    name.className = 'host-name';
    name.textContent = h.alias || h.host || 'UserSend host';
    nameRow.append(name);
    if (h.current) {
      const badge = document.createElement('span');
      badge.className = 'badge';
      badge.textContent = 'This device';
      nameRow.append(badge);
    }
    const sub = document.createElement('div');
    sub.className = 'host-sub';
    const parts = [];
    if (h.host) parts.push(h.host + (h.port ? ':' + h.port : ''));
    if (h.deviceModel) parts.push(h.deviceModel);
    if (h.version) parts.push('v' + h.version);
    sub.textContent = parts.join(' · ');
    meta.append(nameRow, sub);

    li.append(avatar, meta);
    hostList.append(li);
  }
}

async function loadHosts() {
  if (!paired) return;
  try {
    const data = await getJSON('/api/hosts');
    const items = data.items || [];
    const others = items.filter((h) => !h.current).length;
    hostsCount.textContent = String(others);
    hostsCount.classList.toggle('hidden', others === 0);
    hostsError.classList.add('hidden');
    const sig = JSON.stringify(items);
    if (sig === lastHostsSig) return;
    lastHostsSig = sig;
    renderHosts(items);
  } catch (e) {
    handleLoadError(e, hostsError, 'Could not load hosts');
  }
}

/* ------------------------------ activity tab ------------------------------ */

const activityList = document.getElementById('activity-list');
const activityEmpty = document.getElementById('activity-empty');
const activityError = document.getElementById('activity-error');
let lastActivitySig = '';

async function loadActivity() {
  if (!paired) return;
  try {
    const data = await getJSON('/api/activity');
    const items = data.items || [];
    const now = Date.now();
    const sig = items.map((a) => a.id).join(',') + '|' + Math.floor(now / 15000);
    activityEmpty.classList.toggle('hidden', items.length > 0);
    activityError.classList.add('hidden');
    if (sig === lastActivitySig) return;
    lastActivitySig = sig;
    activityList.innerHTML = '';
    for (const a of items) {
      const li = document.createElement('li');
      li.className = 'activity-item';

      const icon = document.createElement('div');
      icon.className = 'activity-icon ' + (a.kind || 'other');
      icon.textContent = activityIcon(a.kind);

      const meta = document.createElement('div');
      meta.className = 'activity-meta';
      const text = document.createElement('div');
      text.className = 'activity-text';
      text.textContent = a.text;
      const when = document.createElement('div');
      when.className = 'activity-time';
      when.textContent = timeAgo(a.at, now) + ' · ' + formatClock(a.at);
      meta.append(text, when);

      li.append(icon, meta);
      activityList.append(li);
    }
  } catch (e) {
    handleLoadError(e, activityError, 'Could not load activity');
  }
}

/* ------------------------------ tabs / polling ------------------------------ */

function refreshAll() {
  if (!paired) return;
  loadFiles();
  loadHosts();
  loadActivity();
}

document.querySelectorAll('.tab').forEach((tab) => {
  tab.addEventListener('click', () => {
    document.querySelectorAll('.tab').forEach((t) => t.classList.remove('active'));
    document.querySelectorAll('.panel').forEach((p) => p.classList.remove('active'));
    tab.classList.add('active');
    document.getElementById(tab.dataset.tab).classList.add('active');
    refreshAll();
  });
});

logoutBtn.addEventListener('click', async () => {
  try {
    await apiFetch('/api/auth/logout', { method: 'POST' });
  } catch (_) { /* already unreachable — just show pairing again */ }
  saveSession('');
  me = null;
  showPairing('You disconnected this device. Pair again to reconnect.', 'info');
});

document.getElementById('refresh').addEventListener('click', loadFiles);
document.getElementById('refresh-hosts').addEventListener('click', loadHosts);
document.getElementById('refresh-activity').addEventListener('click', loadActivity);

setInterval(refreshAll, 5000);
boot();
