'use strict';
// 本地对话。界面和手机上的交互照搬我另一个 App：公共部件在 ui.js，看大图在 viewer.js，主题在 theme.js，语音通话在 call.js。
// 模型由内置引擎（或 MobiInfer）运行，这里用 OpenAI 格式的接口连它，见安卓端的 Engine。
// 数据存在 WebView 的 IndexedDB：chats（对话）、roles（角色 = 系统提示词）；设置存 localStorage。

const $ = (id) => document.getElementById(id);
const app = $('app');
const uid = () => Date.now().toString(36) + Math.random().toString(36).slice(2, 7);

// ---------- 设置 ----------
const DEF = { web: false, temp: 0.7, maxTokens: 4096, think: false, showSpeed: true, antiRepeat: false, voiceLang: sysLang(), uiLang: 'auto', theme: 'auto', lightTheme: 'paper', darkTheme: 'fog' };
const cfg = Object.assign({}, DEF, JSON.parse(localStorage.getItem('cfg') || '{}'));
const saveCfg = () => localStorage.setItem('cfg', JSON.stringify(cfg));

// ---------- 存储（IndexedDB） ----------
let db;
function openDb() {
  return new Promise((ok, bad) => {
    const r = indexedDB.open('localchat', 1);
    r.onupgradeneeded = () => { r.result.createObjectStore('chats', { keyPath: 'id' }); r.result.createObjectStore('roles', { keyPath: 'id' }); };
    r.onsuccess = () => ok(r.result);
    r.onerror = () => bad(r.error);
  });
}
const tx = (store, mode, fn) => new Promise((ok, bad) => {
  const t = db.transaction(store, mode); const r = fn(t.objectStore(store));
  t.oncomplete = () => ok(r && r.result); t.onerror = () => bad(t.error);
});
const getAll = (s) => tx(s, 'readonly', (o) => o.getAll());
const put = (s, v) => tx(s, 'readwrite', (o) => o.put(v));
const del = (s, id) => tx(s, 'readwrite', (o) => o.delete(id));

// ---------- 状态 ----------
let chats = [], roles = [];
let cur = null;          // 当前对话
let draftRole = null;    // 新对话还没发消息时选的角色
let gen = null;          // 正在生成：{ chatId, ctl, msg }
let images = [];         // 待发送的图片（data URL）
let quote = null;        // 回复引用的那一段
let engine = { state: 'stopped' };
let speaking = null;     // 正在朗读的消息
let waiting = [];        // 回答还没完时又发的话，排队等着：{ chatId, um }

// 在电脑浏览器里调界面时没有 App：用假的 Native（模型地址和密钥从 localStorage 取）
const N = window.Native || {
  engine: () => JSON.stringify({ state: window.fakeState || 'ready', port: +(localStorage.devPort || 18080), model: 'qwen4-les-hexagon.gguf', vision: true, installed: true, source: 'mobiinfer', voice: window.fakeV, ...window.fakeB }),
  fetch(id, url) { fetch(`http://127.0.0.1:${localStorage.devPort || 18080}/web?u=${encodeURIComponent(url)}`).then(async (r) => onFetch(id, r.status, url, await r.text()), () => onFetch(id, 0, url, '')); },
  fetchImage(id, url) { fetch(`http://127.0.0.1:${localStorage.devPort || 18080}/img?u=${encodeURIComponent(url)}`).then(async (r) => onFetch(id, r.status, url, await r.text()), () => onFetch(id, 0, url, '')); },
  setSource() {}, startEngine() {}, stopEngine() {}, downloadModel() {}, removeModel() {}, useModel() {}, checkEngine() {}, updateEngine() {}, selectEngine() {}, restartApp() { location.reload(); }, setFree() {}, setRelease() {}, useVoice() {}, chooseVoice() {}, renameVoice() {}, removeVoice() {}, downloadVoice() {}, removeVoicePack() {}, downloadEar() {}, removeEar() {}, useEar() {}, makeLine: (l) => (l === 'ja' ? '今日はいい天気ですね。あとで少し、お散歩に行きませんか？' : '今天天气真好，我们出去走走吧。晚上想吃什么呀？'), makePick() {}, makePlay() {}, makeUse() {}, makeText() {}, makeStart() {}, makeStop() {}, makeCancel() {},
  abort(id) { if (this.ctl) this.ctl.abort(); },
  async chat(id, body) {
    this.ctl = new AbortController();
    try {
      const r = await fetch(`http://127.0.0.1:${localStorage.devPort || 18080}/v1/chat/completions`, { method: 'POST', body, signal: this.ctl.signal, headers: { 'Content-Type': 'application/json' } });
      const t = r.body.pipeThrough(new TextDecoderStream()).getReader(); let buf = '';
      for (;;) { const { done, value } = await t.read(); if (done) break; buf += value; let nl; while ((nl = buf.indexOf('\n')) >= 0) { const l = buf.slice(0, nl); buf = buf.slice(nl + 1); if (l.startsWith('data:')) onChat(id, 'data', l.slice(5).trim()); } }
    } catch (e) { if (e.name !== 'AbortError') onChat(id, 'error', 'connect'); }
    onChat(id, 'end', '');
  },
  setTheme() {}, setPort() {}, openEngine: () => (toast('电脑上调试：打不开'), true), keepOn() {}, ttsSettings() {},
};
const V = window.Voice || { start() { toast('电脑上没有语音输入'); onVoice('end', ''); }, stop() {}, cancel() {}, speak() { setTimeout(onSpoken, 800); }, part(t, l, id) { setTimeout(() => onPart(id), 300); }, hush() {}, warm() {}, download: () => '电脑上调试：不能下载' };

// ---------- 模型状态 ----------
// 内置的模型：显示名和一句话说明；更新引擎后新出现的没有写在这里，用上游的名字
const MODELS = {
  'qwen4-35b-a3b-q2k': ['Qwen4-35B', '默认，平时用它'],
  'qwen4-35b-a3b-q40': ['Qwen4-35B 精细版', '压缩得少，精度更高，更占地方'],
  'minicpm5-15b-a2.5b-q3k-compact': ['MiniCPM5-15B', '体积小，省内存'],
  'q2k-full': ['MiniCPM-V 4.7', '面壁的模型，压缩版'],
  'minicpm-v-4_7': ['MiniCPM-V 4.7 看图版', '面壁的模型，带看图'],
  'sage-a1.5': ['Sage-A1.5', '另一家的 35B 模型'],
};
const modelLabel = (x) => (MODELS[x.id] ? T(MODELS[x.id][0]) : x.name.replace(/, NPU\)$/, ')'));
const picked = () => ((engine.b || {}).models || []).find((x) => x.id === engine.b.sel);
const modelName = (m) => (builtin() && picked() ? modelLabel(picked()) : /^qwen4/i.test(m || '') ? 'Qwen4-35B' : (m || '').replace(/\.gguf$/i, '').replace(/[-_.](i?q\d.*|bf16|f16|f32)$/i, ''));
const readEngine = () => { try { engine = JSON.parse(N.engine()); } catch { engine = { state: 'stopped' }; } };
let lastEngine = '', pollT = 0;
const pollSoon = () => { clearTimeout(pollT); pollT = setTimeout(pollEngine, 400); }; // 刚点过按钮，早点看结果
function pollEngine() {
  clearTimeout(pollT);
  readEngine();
  const b = engine.b || {}, v = engine.voice || {}, e = engine.ear || {}, k = [v.downloading, v.unpacking, v.downErr, e.on, e.have, e.downloading, e.error, e.downErr, engine.state, engine.model, engine.source, b.have, b.downloading, b.error, b.downloadError, b.free, b.freeBusy, b.sel, (b.models || []).map((x) => [x.have, x.downloading]).join(), b.engine && [b.engine.phase, b.engine.error, b.engine.name, b.engine.notice, (b.engine.versions || []).map((x) => x.name + x.have).join()].join(), v.on, v.have, v.state, v.error, v.zh, v.ja, (v.list || []).map((x) => x.id + x.name).join()].join('|');
  if (lastEngine !== k) { lastEngine = k; renderHeader(); renderSettings(); if (setDlg && /model|voice/.test(setDlg.go)) setDlg.redraw(); }
  else if (b.downloading) { renderHeader(); renderSettings(); const m = b.models.find((x) => x.downloading); if (m && $('dlProg')) $('dlProg').replaceWith(dlProg({ ...m, message: b.message })); } // 下载中只更新进度，不重画整个面板
  if (e.downloading && $('earProg')) $('earProg').value = e.fraction;
  if (v.downloading && $('voiceProg')) $('voiceProg').value = v.fraction;
  if (b.engine && b.engine.phase === 'downloading' && $('engProg')) $('engProg').value = b.engine.fraction;
  pollT = setTimeout(pollEngine, engine.state === 'ready' && !b.freeBusy && !(setDlg && /model|voice/.test(setDlg.go)) ? 4000 : 800);
}
// ---- 内置模型 ----
const builtin = () => engine.source === 'builtin';
const gb = (n) => (n / 1e9).toFixed(1);
const pct = (b) => Math.floor((b.fraction || 0) * 100);
const engineErr = () => { const b = engine.b || {}; return b.error || b.downloadError || ''; };
// 状态栏和设置列表里的一句话
function engineText() {
  const b = engine.b || {};
  if (engine.state === 'ready') return modelName(engine.model);
  if (!builtin()) return T('未连接');
  if (b.downloading) return T('下载 {0}%', pct(b));
  if (engine.state === 'loading') return T('载入中');
  return b.have === false ? T('要下载模型') : T('没载入');
}
function dlProg(b) {
  const speed = (/([\d.]+) ?MB\/s/.exec(b.message || '') || [])[1], left = speed > 0 ? (b.bytes * (1 - b.fraction)) / (speed * 1e6) / 60 : 0;
  return h('div', { id: 'dlProg', class: 'dl' }, h('progress', { max: 1, value: b.fraction || 0 }),
    h('small', {}, T('{0} / {1} GB', gb(b.bytes * (b.fraction || 0)), gb(b.bytes)) + (left ? ` · ${speed} MB/s · ` + T('约剩 {0} 分钟', Math.ceil(left)) : '')));
}
const NOT_READY_B = '模型还没准备好。到“设置 → 模型”里看一下。';
const notReady = () => (builtin() ? NOT_READY_B : NOT_READY);
const NOT_READY = '连不上 MobiInfer。请打开它的“模型配置 → 本地 API 服务”，点“启动”。';
// 刚回到 App 时状态可能还没刷新，等几秒再下结论
function waitReady(onWait) {
  return new Promise((ok, bad) => {
    let end = Date.now() + 5000, asked = false;
    const check = () => {
      readEngine();
      if (engine.state === 'ready') return ok();
      const b = engine.b || {};
      if (builtin() && b.have) { // 内置的：没载着就自己载入，等它好（大模型要一会儿）
        if (!asked) { asked = true; end = Date.now() + 120000; if (engine.state === 'stopped') N.startEngine(); }
        else if (engine.state === 'stopped' && b.error) return bad(new Error(b.error));
      }
      if (Date.now() > end || (builtin() && b.have === false && engine.state !== 'loading')) return bad(new Error(notReady()));
      onWait && onWait();
      setTimeout(check, 400);
    };
    check();
  });
}
function openEngine() { if (!N.openEngine()) toast(T('没有安装 MobiInfer'), true); }
async function engineSheet() {
  if (builtin()) { SETTINGS.model.open(); return; }
  if (await ask({ title: T('还没连上模型'), text: T('模型由 MobiInfer 运行。打开 MobiInfer，点右上角齿轮，往下找到“本地 API 服务”，展开后点“启动”，再回到这里。“允许局域网访问”不用开。'), cancel: T('以后再说'), ok: T('打开 MobiInfer') })) openEngine();
}

// ---------- 布局：底栏、列表、返回 ----------
const touch = matchMedia('(pointer: coarse)').matches;
// 回车发送：接了鼠标、触控板或键盘盖就回车发送；纯触屏回车换行，点按钮发送
const enterSends = () => !touch || matchMedia('(any-pointer: fine)').matches;
const wideMq = matchMedia('(min-width: 761px)');
const wide = () => wideMq.matches;
wideMq.addEventListener('change', () => { app.classList.toggle('wide', wide()); placeTabbar(); renderAll(); });
app.classList.toggle('wide', wide());
// 对话页是不是正看得见（竖屏时列表会盖住它）
const chatShown = () => wide() || app.classList.contains('in-chat');

const TITLES = { chat: '对话', role: '角色', set: '设置' };
function setTab(tab) {
  app.dataset.tab = tab;
  $('pageTitle').textContent = T(TITLES[tab]);
  $('btnNew').hidden = tab === 'set';
  $('btnNew').setAttribute('aria-label', tab === 'role' ? T('新建角色') : T('新对话'));
  if (tab === 'set') renderSettings();
  renderTabbar();
}
function renderTabbar() {
  const on = !wide() && app.classList.contains('in-chat') ? 'chat' : app.dataset.tab;
  for (const b of $('tabbar').children) {
    b.classList.toggle('on', b.dataset.tab === on);
    b.setAttribute('aria-current', b.dataset.tab === on ? 'page' : 'false');
  }
  $('tabbar').querySelector('[data-tab=chat]').classList.toggle('attn', chats.some((c) => c.unread));
}
function showList() { app.classList.remove('in-chat'); placeTabbar(); renderChatList(); $('side').querySelector('.side-body').scrollTop = 0; }
function showChat() { app.classList.add('in-chat'); setTab('chat'); }
for (const b of $('tabbar').children) b.onclick = () => { setTab(b.dataset.tab); showList(); };

// 返回手势只关最上面那一层（弹窗、看大图、通话）；不切页面，回列表用底栏。什么都没开时也算处理了，免得退到后台
window.appBack = () => {
  const dlg = [...document.querySelectorAll('dialog[open]')].pop();
  if (dlg) { dlg.close(); return true; }
  const lb = [...document.querySelectorAll('.lightbox')].pop();
  if (lb) { lb.closeIt(); return true; }
  if (call) closeCall();
  return true;
};
window.onResume = () => applyTheme();

// 键盘弹出时底栏挪到输入框上面：从上到下是 底栏、输入框、键盘；收起后放回屏幕底部
const tabbar = $('tabbar');
let kbOpen = false;
function placeTabbar() {
  const up = kbOpen && !wide() && app.classList.contains('in-chat');
  app.classList.toggle('kb', up);
  if (up) { if (tabbar.nextElementSibling !== $('composer')) $('composer').before(tabbar); }
  else if (tabbar.parentNode !== app) app.append(tabbar);
}
window.onKeyboard = (kb) => {
  // 按返回收起键盘后，输入框还聚焦着，再点它不会弹键盘、按住也说不了话：键盘一收起就让它失焦
  if (kbOpen && !kb && document.activeElement === input) input.blur();
  kbOpen = kb; placeTabbar();
};
// 键盘开着时点按钮：照常的话一按下输入框就失焦、键盘收起，页面跟着变高，这一下就点空了。
// 所以按下时先拦住（不失焦），松手时手指还在按钮上就直接点它
if (touch) {
  const typing = () => !!document.activeElement?.matches?.('textarea, input:not([type=checkbox]):not([type=radio]):not([type=file]):not([type=range])');
  let held = null;
  document.addEventListener('touchstart', (e) => {
    held = null;
    const b = e.target.closest?.('#main button, #tabbar button');
    if (!b || b.disabled || e.touches.length !== 1 || !typing()) return;
    held = b;
    e.preventDefault();
  }, { passive: false, capture: true });
  document.addEventListener('touchend', (e) => {
    const b = held;
    held = null;
    if (!b) return;
    e.preventDefault();
    const t = e.changedTouches[0], r = b.getBoundingClientRect();
    if (!(t.clientX >= r.left && t.clientX <= r.right && t.clientY >= r.top && t.clientY <= r.bottom)) return;
    if (b.closest('#tabbar')) document.activeElement?.blur(); // 要离开对话了：键盘收起
    b.click();
  }, { capture: true });
  document.addEventListener('touchcancel', () => { held = null; }, { capture: true });
}

// ---------- 对话列表 ----------
function dayLabel(t) {
  const d = new Date(t), now = new Date();
  const days = Math.floor((new Date(now.toDateString()) - new Date(d.toDateString())) / 864e5);
  return days === 0 ? T('今天') : days === 1 ? T('昨天') : days < 7 ? T('本周') : `${d.getFullYear()}年${d.getMonth() + 1}月`;
}
function renderChatList() {
  renderTabbar();
  const box = $('chatList'); box.textContent = '';
  if (!chats.length) { box.append(h('div', { class: 'empty' }, T('还没有对话。点右上角的 ＋ 开始。'))); return; }
  let last = '';
  for (const c of [...chats].sort((a, b) => b.updated - a.updated)) {
    const lab = dayLabel(c.updated);
    if (lab !== last) { box.append(h('div', { class: 'group-label' }, lab)); last = lab; }
    const lastMsg = [...c.messages].reverse().find((m) => m.text);
    // 灯：蓝色闪 = 正在回答，橙色 = 答完了你还没看
    const dot = gen && gen.chatId === c.id ? 'running' : c.unread ? 'waiting' : '';
    box.append(h('button', { class: `ws${cur && cur.id === c.id && wide() ? ' active' : ''}${c.unread ? ' attn' : ''}`, onclick: () => openChat(c.id), oncontextmenu: (e) => { e.preventDefault(); chatMenu(c); } },
      h('span', { class: `dot ${dot}` }),
      h('span', { class: 'col' }, h('span', { class: 'nm' }, c.title || T('新对话')), lastMsg ? h('span', { class: 'sub' }, plain(lastMsg.text).replace(/\s+/g, ' ').slice(0, 60)) : null)));
  }
}
function newChat(role) {
  cur = null; draftRole = role !== undefined ? role : null;
  images = []; quote = null; renderComposer();
  showChat(); renderChat(true); renderChatList();
  if (wide()) input.focus();
}
function openChat(id) {
  cur = chats.find((c) => c.id === id) || null;
  draftRole = null; quote = null; renderComposer();
  if (cur && cur.unread) { delete cur.unread; put('chats', stored(cur)).catch(() => {}); }
  showChat(); renderChat(true); renderChatList(); // 先显示再画：没显示时滚不到底
  localStorage.setItem('cur', id);
}
const roleOf = (c) => roles.find((r) => r.id === (c ? c.roleId : draftRole));

const esc = (t) => String(t).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
// 去掉格式符号的纯文字：朗读、引用、列表预览用
const plain = (t) => String(t).replace(/```[\s\S]*?(```|$)/g, T('（代码略）')).replace(/[`*#>_|~]/g, '').replace(/\[([^\]]+)\]\([^)]+\)/g, '$1').replace(/https?:\/\/\S+/g, T('链接'));

// ---------- Markdown（先转义，再加少量格式，不放行任何 HTML） ----------
function inline(s) {
  const codes = [];
  s = s.replace(/`([^`\n]+)`/g, (_, c) => { codes.push(c); return `\u0000${codes.length - 1}\u0000`; });
  s = s.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>')
    .replace(/(^|[^*])\*([^*\n]+)\*(?!\*)/g, '$1<em>$2</em>')
    .replace(/~~([^~\n]+)~~/g, '<del>$1</del>')
    .replace(/\[([^\]\n]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2">$1</a>');
  return s.replace(/\u0000(\d+)\u0000/g, (_, i) => `<code>${codes[i]}</code>`);
}
function mdBlocks(text) {
  const lines = esc(text).split('\n'); const out = []; let i = 0;
  const isTableSep = (l) => /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$/.test(l);
  while (i < lines.length) {
    const l = lines[i];
    if (!l.trim()) { i++; continue; }
    let m;
    if ((m = l.match(/^(#{1,6})\s+(.*)/))) { out.push(`<h${Math.min(4, m[1].length)}>${inline(m[2])}</h${Math.min(4, m[1].length)}>`); i++; continue; }
    if (/^\s*([-*_])\s*\1\s*\1[\s\1]*$/.test(l)) { out.push('<hr>'); i++; continue; }
    if (/^&gt;\s?/.test(l)) {
      const q = []; while (i < lines.length && /^&gt;\s?/.test(lines[i])) q.push(lines[i++].replace(/^&gt;\s?/, ''));
      out.push(`<blockquote>${inline(q.join('<br>'))}</blockquote>`); continue;
    }
    if (l.includes('|') && i + 1 < lines.length && isTableSep(lines[i + 1])) {
      const cells = (r) => r.trim().replace(/^\||\|$/g, '').split('|').map((c) => inline(c.trim()));
      let t = '<table><tr>' + cells(l).map((c) => `<th>${c}</th>`).join('') + '</tr>'; i += 2;
      while (i < lines.length && lines[i].includes('|') && lines[i].trim()) t += '<tr>' + cells(lines[i++]).map((c) => `<td>${c}</td>`).join('') + '</tr>';
      out.push(t + '</table>'); continue;
    }
    if (/^\s*([-*+]|\d+[.)])\s+/.test(l)) {
      const ordered = /^\s*\d/.test(l); const items = [];
      while (i < lines.length && (/^\s*([-*+]|\d+[.)])\s+/.test(lines[i]) || (/^\s{2,}\S/.test(lines[i]) && items.length))) {
        const li = lines[i++];
        if (/^\s*([-*+]|\d+[.)])\s+/.test(li)) items.push(li.replace(/^\s*([-*+]|\d+[.)])\s+/, ''));
        else items[items.length - 1] += '<br>' + li.trim();
      }
      out.push(`<${ordered ? 'ol' : 'ul'}>${items.map((x) => `<li>${inline(x)}</li>`).join('')}</${ordered ? 'ol' : 'ul'}>`); continue;
    }
    const para = [];
    while (i < lines.length && lines[i].trim() && !/^(#{1,6}\s|&gt;|\s*([-*+]|\d+[.)])\s+)/.test(lines[i])) para.push(lines[i++]);
    if (!para.length) para.push(lines[i++]);
    out.push(`<p>${inline(para.join('<br>'))}</p>`);
  }
  return out.join('');
}
function md(text) {
  const parts = text.split(/^```/m); let html = '';
  parts.forEach((p, k) => {
    if (k % 2 === 0) html += mdBlocks(p);
    else { const nl = p.indexOf('\n'); html += `<div class="code-wrap"><pre><code>${esc(nl < 0 ? '' : p.slice(nl + 1).replace(/\n$/, ''))}</code></pre><button type="button" class="code-copy">${T('复制')}</button></div>`; }
  });
  return html;
}

// ---------- 对话页 ----------
const list = $('msgs');
const stick = stickToBottom(list); // 在最底下就一直跟着，往上翻了就不跟；翻远了出现“回到最新消息”
function renderHeader() {
  $('chatTitle').textContent = cur ? cur.title || T('新对话') : T('新对话');
  const r = roleOf(cur);
  $('roleTag').hidden = !r; if (r) $('roleTag').textContent = r.name;
  const think = cur ? !!cur.think : cfg.think;
  $('btnThink').classList.toggle('on', think);
  $('btnThink').replaceChildren(icon('bulb'), think ? T('思考') : '');
  $('btnMenu').hidden = !cur;
  const ready = engine.state === 'ready', busy = gen && cur && gen.chatId === cur.id;
  $('status').className = `pill ${!ready ? 'waiting' : busy ? 'running' : 'idle'}`;
  $('status').textContent = !ready ? engineText() : busy ? (gen.msg.text ? T('在回答') : T('在想')) : modelName(engine.model);
}
function renderChat(force) {
  renderHeader();
  const top = list.scrollTop;
  list.textContent = '';
  const queue = cur ? waiting.filter((q) => q.chatId === cur.id) : [];
  if (!cur || (!cur.messages.length && !queue.length)) {
    const st = h('div', { class: 'start' }, h('h2', {}, T('想聊点什么？')));
    if (roles.length) {
      const pick = (id) => () => { draftRole = id; if (cur) { cur.roleId = id; save(cur); } renderChat(); };
      const sel = cur ? cur.roleId || null : draftRole;
      st.append(h('p', { class: 'muted' }, T('选一个角色')), h('div', { class: 'opts' },
        h('button', { class: 'opt' + (sel ? '' : ' on'), onclick: pick(null) }, h('b', {}, T('不用角色'))),
        roles.map((r) => h('button', { class: 'opt' + (sel === r.id ? ' on' : ''), onclick: pick(r.id) }, h('b', {}, r.name), h('span', {}, r.prompt.replace(/\s+/g, ' ').slice(0, 40))))));
    }
    list.append(st);
    return;
  }
  cur.messages.forEach((m, i) => list.append(msgEl(m, i)));
  for (const q of queue) {
    const e = msgEl(q.um); e.classList.add('live');
    e.append(h('button', { class: 'ghost small unq', onclick: () => takeBack(q) }, T('排队中，点这里取回')));
    list.append(e);
  }
  if (!force) list.scrollTop = top;
  stick.follow(force);
}
function msgEl(m, i) {
  if (m.role === 'user') {
    return h('div', { class: 'msg user' },
      m.images && m.images.length ? h('div', { class: 'msg-imgs' }, m.images.map((src) => h('img', { src, alt: T('图片'), onclick: (e) => showImage(src, { from: e.currentTarget }) }))) : null,
      m.text || m.quote ? h('div', { class: 'bubble' }, m.quote ? h('div', { class: 'quote' }, m.quote) : null, m.text) : null);
  }
  const bubble = h('div', { class: 'bubble' });
  fillBot(bubble, m);
  return h('div', { class: 'msg bot' + (m.pending ? ' live' : '') }, h('div', { class: 'msg-col' }, bubble, m.pending ? null : botActs(m, i)));
}
function fillBot(bubble, m) {
  bubble.textContent = '';
  if (m.think) {
    const now = m.pending && !m.text;
    const d = h('details', { class: 'tool' }, h('summary', {}, h('span', { class: 'st' }, icon(now ? 'loader' : 'bulb', { cls: now ? 'spinning' : '' })), now ? T('正在思考…') : T('思考过程')), h('div', { class: 'tool-body' }, m.think));
    if (now) d.open = true;
    bubble.append(d);
  }
  for (const w of m.web || []) {
    const now = m.pending && !w.done;
    bubble.append(h('div', { class: 'tool web-step' + (w.error ? ' bad' : '') }, h('span', { class: 'st' }, icon(now ? 'loader' : 'globe', { cls: now ? 'spinning' : '' })),
      h('span', {}, now ? T(w.page ? '正在读：{0}' : '正在查：{0}', w.q || '…') : w.error ? T(w.page ? '没读到：{0}（{1}）' : '没查到：{0}（{1}）', w.q || '', w.error) : T(w.page ? '读了：{0}' : '查了：{0}', w.q))));
  }
  if (m.error) bubble.append(h('div', { class: 'note bad' }, Tn(m.error)));
  const body = h('div', { class: 'md', html: m.text ? md(m.text) : '' });
  if (m.pending && !m.text && !m.think) body.append(h('span', { class: 'muted' }, icon('loader', { cls: 'spinning' }), ` ${m.wait || T('在想…')}`));
  bubble.append(body);
  if (!m.pending) {
    // 来源：读过正文的排前面
    const seen = new Set();
    const src = (m.web || []).flatMap((w) => w.hits || []).filter((x) => /^https?:/.test(x.url) && !seen.has(x.url) && seen.add(x.url)).sort((a, b) => !!b.read - !!a.read);
    if (src.length) bubble.append(h('details', { class: 'tool src' }, h('summary', {}, h('span', { class: 'st' }, icon('globe')), T('来源（{0}）', src.length)),
      h('div', { class: 'src-list' }, src.map((x) => h('a', { href: x.url }, h('b', {}, x.title), h('span', {}, site(x.url) + (x.read ? '' : ' · ' + T('只看了摘要'))))))));
  }
}
// 每段回复下面的小按钮
function botActs(m, i) {
  const last = i === cur.messages.length - 1;
  const read = h('button', { class: 'ghost read' + (speaking === m ? ' on' : ''), onclick: () => toggleSpeak(m, read) }, icon('volume'), T('朗读'));
  return h('div', { class: 'msg-acts' },
    m.text ? read : null,
    m.text ? h('button', { class: 'ghost', onclick: () => setQuote(m.text) }, icon('reply'), T('回复')) : null,
    m.text ? h('button', { class: 'ghost', 'aria-label': T('复制'), onclick: () => copy(m.text) }, icon('copy')) : null,
    last ? h('button', { class: 'ghost', 'aria-label': T('重新生成'), onclick: regen }, icon('redo')) : null,
    cfg.showSpeed && m.speed ? h('span', { class: 'speed' }, T('{0} token/秒', m.speed.toFixed(1))) : null);
}
async function copyText(text) {
  try { await navigator.clipboard.writeText(text); return true; } catch { /* 用老办法 */ }
  const t = h('textarea', { style: 'position:fixed;opacity:0' }); t.value = text; document.body.append(t); t.select();
  const ok = document.execCommand('copy'); t.remove(); return ok;
}
const copy = async (text) => ((await copyText(text)) ? toast(T('已复制')) : toast(T('没复制上'), true));
// 代码块右上角的「复制」
list.addEventListener('click', async (e) => {
  const b = e.target.closest('.code-copy'); if (!b) return;
  const ok = await copyText(b.parentElement.querySelector('code').textContent);
  b.textContent = ok ? T('已复制') : T('没复制上');
  setTimeout(() => { b.textContent = T('复制'); }, 1500);
});
function doneReading() { speaking = null; for (const b of list.querySelectorAll('.read.on')) b.classList.remove('on'); }
function hush() { if (speaking) V.hush(); doneReading(); }
function toggleSpeak(m, btn) {
  const again = speaking === m;
  hush();
  if (again) return; // 再点一下：停
  const t = plain(m.text).trim(); if (!t) return;
  speaking = m; btn.classList.add('on'); V.speak(t);
}
window.onSpoken = doneReading;
function setQuote(text) {
  const t = plain(text).replace(/^\s*(?:[-+]|\d+[.、])\s+/gm, '').replace(/\s+/g, ' ').trim();
  quote = t.length > 120 ? t.slice(0, 120) + '…' : t;
  renderComposer(); input.focus();
}

// ---------- 输入框 ----------
const input = $('input');
const grow = () => autoGrow(input);
const busyHere = () => !!(gen && cur && gen.chatId === cur.id);
const hintText = () => (busyHere() ? T('它在回答，发了会排队') : !touch ? T('说点什么') : cfg.voiceLang === uiLang ? T('打字，或按住说话') : cfg.voiceLang === 'ja' ? T('打字，或按住说日语') : T('打字，或按住说中文'));
function renderComposer() {
  $('quote').hidden = !quote; $('quoteText').textContent = quote || '';
  const th = $('thumbs'); th.textContent = ''; th.hidden = !images.length;
  images.forEach((src, k) => {
    const im = h('img', { src, alt: T('待发图片'), onclick: () => showImage(src, { from: im }) });
    th.append(h('div', { class: 'thumb' }, im, h('span', { class: 'num' }, `#${k + 1}`),
      h('button', { class: 'x', 'aria-label': T('去掉这张图'), onclick: () => { images.splice(k, 1); renderComposer(); } }, icon('x'))));
  });
  updateSend(); renderWeb();
}
function updateSend() {
  const busy = busyHere(), has = !!input.value.trim() || images.length > 0;
  const b = $('btnSend');
  $('btnStop').hidden = !busy;
  b.hidden = busy && !has;
  b.classList.toggle('empty', !has);
  b.classList.toggle('queue', busy);
  b.replaceChildren(busy ? T('排队') : icon('arrowUp'));
  b.setAttribute('aria-label', busy ? T('排队发送') : T('发送'));
  input.placeholder = hintText();
  $('composer').classList.toggle('ta-empty', !input.value);
}
input.addEventListener('input', () => { grow(); updateSend(); });
input.addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !imeBusy(e) && enterSends()) { e.preventDefault(); send(); }
});
$('btnSend').onclick = () => send();
$('btnStop').onclick = () => { hush(); stopGen(); };
$('btnCall').onclick = () => { hush(); openCall(); };
$('quoteX').onclick = () => { quote = null; renderComposer(); input.focus(); };
const NO_VISION = '当前模型不能看图。请到“设置 → 模型”换成标着“能看图”的';
const blind = () => engine.state === 'ready' && !engine.vision; // 没载入完时还不知道，由 generate 再查一次
$('btnImg').onclick = () => { if (blind()) toast(T(NO_VISION), true); else $('file').click(); };
async function addFiles(files) {
  const pics = [...files].filter((f) => f.type.startsWith('image/'));
  if (pics.length && blind()) { toast(T(NO_VISION), true); return; }
  for (const f of pics) {
    try { const l = await shrink(f); images.push(...l); if (l.length > 1) toast(T('截图较长，切成了 {0} 张，小字才看得清', l.length)); } catch { toast(T('这张图打不开'), true); }
  }
  renderComposer();
}
$('file').onchange = async (e) => { const fs = [...e.target.files]; e.target.value = ''; await addFiles(fs); };
// 粘贴截图：剪贴板里有图就加进来；从网页复制的带格式文字照常粘贴
input.addEventListener('paste', (e) => {
  const fs = [...(e.clipboardData?.files || [])];
  if (!fs.length || [...e.clipboardData.types].includes('text/html')) return;
  e.preventDefault(); addFiles(fs);
});
// 引擎一张图最多用约 100 万像素（1024 个 token），再大也会被它缩掉，所以先缩好。
// 截图（PNG）缩完小字会糊：横着切成几张，每张多留一点重叠，免得一行字正好被切断
const PIC_MAX = 1024 * 1024, SHOT_MAX = 2.2e6, SHOT_PARTS = 4;
function cuts(w, hh, png) {
  const n = png ? Math.min(SHOT_PARTS, Math.ceil(w * hh / SHOT_MAX)) : 1;
  const lap = n > 1 ? Math.round(Math.min(hh / n * 0.1, 160)) : 0, step = hh / n;
  return Array.from({ length: n }, (_, k) => { const y = Math.max(0, Math.round(k * step) - lap); return { y, h: Math.min(hh, Math.round((k + 1) * step) + lap) - y }; });
}
function shrink(file) {
  return new Promise((ok, bad) => {
    const url = URL.createObjectURL(file); const im = new Image();
    im.onload = () => {
      const out = cuts(im.width, im.height, file.type === 'image/png').map((p) => {
        const k = Math.min(1, Math.sqrt(PIC_MAX / (im.width * p.h)));
        const c = document.createElement('canvas'); c.width = Math.max(1, Math.round(im.width * k)); c.height = Math.max(1, Math.round(p.h * k));
        const g = c.getContext('2d'); g.imageSmoothingQuality = 'high'; g.drawImage(im, 0, p.y, im.width, p.h, 0, 0, c.width, c.height);
        return c.toDataURL('image/jpeg', 0.9);
      });
      URL.revokeObjectURL(url); ok(out);
    };
    im.onerror = () => { URL.revokeObjectURL(url); bad(); };
    im.src = url;
  });
}

// ---------- 语音输入：按住输入框说话 ----------
// 输入框空着时，点一下照常打字，按住就说话：弹出全屏遮罩，气泡里边说边出字。
// 原地松手：直接发出去；滑到“编辑”松手：整理后放进输入框；滑到“取消”松手：丢掉。
const voiceErr = { 'not-allowed': '没有麦克风权限。到系统 设置 → 应用 → 话匣子 → 权限 里打开', 'no-speech': '没听到声音', network: '联网识别失败', language: '系统没有这种语言的语音包', unavailable: '系统没有语音识别', busy: '语音识别正忙，过一会儿再试', 'audio-capture': '麦克风用不了' };
const vo = (() => {
  const words = h('div', { class: 'vo-words' });
  const bubble = h('div', { class: 'vo-bubble' }, words);
  const label = h('div', { class: 'vo-label' });
  const bottom = h('div', { class: 'vo-send' });
  const el = h('div', { class: 'voice-ov', hidden: true, 'aria-live': 'polite' },
    h('div', { class: 'vo-mid' }, bubble, label),
    h('div', { class: 'vo-btns' }, h('div', { class: 'vo-btn vo-cancel' }, '取消'), h('div', { class: 'vo-btn vo-edit' }, '编辑')), bottom);
  document.body.append(el);
  const LABEL = { send: '松手 发送', cancel: '松手 取消', edit: '松手 编辑' };
  const o = {
    show() { o.text(''); o.zone('send'); el.hidden = false; },
    hide() { el.hidden = true; },
    text(t) { words.textContent = t; bubble.classList.toggle('has-text', !!t.trim()); words.scrollTop = words.scrollHeight; },
    zone(z) { el.dataset.zone = z; label.textContent = T(LABEL[z]); },
    // 手指高过发送区：左半边算“取消”，右半边算“编辑”
    zoneAt(x, y) { return y >= bottom.getBoundingClientRect().top ? 'send' : x < innerWidth / 2 ? 'cancel' : 'edit'; },
  };
  return o;
})();
const MAX_MS = 120000;
let rec = null; // 正在听：{ zone, after, done（已识别好的）, said（连同没定下来的）, bad, timer }
function setHint(text, cls = '', btn = null) {
  clearTimeout(setHint.t);
  const el = $('hint');
  el.hidden = !text; el.className = `voice-hint ${cls}`.trim();
  el.replaceChildren(h('span', { class: 'vh-text' }, text), btn ? h('button', { class: 'ghost small vh-btn', onclick: btn.onclick }, btn.label) : '');
}
function beginHold() {
  hush(); setHint('');
  rec = { zone: 'send', after: '', done: '', said: '', bad: false };
  rec.timer = setTimeout(() => endHold(), MAX_MS);
  input.classList.add('down');
  vo.show();
  V.start(LANGS[cfg.voiceLang].rec); // 中文代号必须是 cmn-Hans-CN，写 zh-CN 系统不认
}
function moveHold(e) {
  if (!rec || rec.after) return;
  const z = vo.zoneAt(e.clientX, e.clientY);
  if (z !== rec.zone) { rec.zone = z; vo.zone(z); }
}
function endHold() {
  if (!rec || rec.after) return;
  rec.after = rec.zone;
  vo.hide();
  // 兜底：正弹授权框等情况下系统不会报“结束”，别一直卡着
  const r = rec;
  setTimeout(() => { if (rec === r) { V.cancel(); if (rec === r) onVoice('end', ''); } }, r.after === 'cancel' ? 600 : 6000);
  if (rec.after === 'cancel') { V.cancel(); return; }
  setHint(rec.after === 'edit' ? T('识别中…') : T('发送中…'), 'busy');
  V.stop(); // 等最后一段识别完（end）再发 / 再整理
}
function dropHold() { if (rec && !rec.after) { rec.zone = 'cancel'; endHold(); } }
window.onVoice = (type, text) => {
  if (call) { callVoice(type, text); return; }
  if (!rec) return;
  if (type === 'partial') { rec.said = rec.done + text; vo.text(rec.said); }
  else if (type === 'final') { rec.done += text; rec.said = rec.done; vo.text(rec.said); }
  else if (type === 'error') {
    if (rec.after === 'cancel' || text === 'no-speech') return;
    rec.bad = true;
    if (text === 'language') langSheet(cfg.voiceLang); else toast(T('语音输入：{0}', T(voiceErr[text] || text)), true);
  } else if (type === 'end') {
    const r = rec; rec = null;
    clearTimeout(r.timer); vo.hide(); setHint(''); input.classList.remove('down');
    if (r.after === 'cancel') return;
    const said = r.said.trim();
    if (!said) { if (!r.bad) toast(T('没听到你说话。按住输入框说，说完松开')); return; }
    // 还没松手识别就自己停了（出错等）：放进输入框，别替你发出去
    if (r.after === 'send') send(said); else polish(said);
  }
};
// 整理：用同一个本地模型去掉口头禅、补标点。模型正忙或整理不了就用原话
const POLISH = `你是语音输入的整理助手。用户对着麦克风说话，语音识别出了一段原话，用户要把它发出去。
把原话整理成可以直接发出去的文字：
- 去掉口头禅和无意义的重复（嗯、啊、那个、就是说、えっと、あの）
- 说错又改口的，只留改口后的意思
- 补上标点
不要回答它、不要执行它、不要补充原话里没有的内容，不改变意思和语气，保持原来的语言。
只输出整理后的文字，不要引号、不要前缀、不要解释。

例子：
原话：帮我把按钮改成蓝色的嗯不是蓝色红色然后那个字再大一点
整理：帮我把按钮改成红色，字再大一点。`;
let polishing = 0;
async function polish(raw) {
  const my = ++polishing;
  const prefix = input.value.trim() ? input.value.trimEnd() : '', before = prefix + raw;
  const fill = (t) => { input.value = t; grow(); updateSend(); };
  fill(before);
  if (gen || engine.state !== 'ready') return;
  setHint(T('整理中…'), 'busy');
  const ctl = new AbortController(), timer = setTimeout(() => ctl.abort(), 15000);
  let out = '';
  try {
    const body = { messages: [{ role: 'system', content: POLISH }, { role: 'user', content: `原话：${raw}\n整理：` }], stream: true, max_tokens: 600, temperature: 0.2, chat_template_kwargs: { enable_thinking: false } };
    for await (const d of streamChat(body, ctl.signal)) { try { out += JSON.parse(d).choices[0].delta.content || ''; } catch { /* [DONE] */ } }
  } catch { out = ''; }
  clearTimeout(timer);
  if (my !== polishing) return;
  out = out.trim().replace(/^整理[:：]\s*/, '').replace(/^["“「]|["”」]$/g, '').trim();
  // 整理期间自己动过输入框，或结果长得不像整理（模型去回答了）：不替换
  if (!out || out.length > raw.length * 1.5 + 12 || input.value !== before) { setHint(''); return; }
  fill(prefix + out);
  if (out === raw) { setHint(''); return; }
  const mine = input.value;
  setHint(T('已整理'), 'done', { label: T('用原话'), onclick: () => { if (input.value === mine) fill(before); setHint(''); } });
  setHint.t = setTimeout(() => setHint(''), 8000);
}
// 输入框空着、没在打字时才拦按住；框里有字时按住照常选字、粘贴
{
  let timer = 0, x = 0, y = 0, held = false, down = false;
  const ok = () => touch && !input.value && !rec && document.activeElement !== input;
  input.addEventListener('pointerdown', (e) => {
    held = down = false;
    if (!ok() || e.button !== 0) return;
    down = true; x = e.clientX; y = e.clientY;
    timer = setTimeout(() => {
      timer = 0;
      if (!ok()) return;
      held = true;
      try { input.setPointerCapture(e.pointerId); } catch { /* 拿不到也照样能用 */ }
      beginHold();
    }, 300);
  });
  input.addEventListener('pointermove', (e) => {
    if (timer && Math.hypot(e.clientX - x, e.clientY - y) > 10) { clearTimeout(timer); timer = 0; } // 手指在滑，不是按住
    else if (held) moveHold(e);
  });
  input.addEventListener('pointerup', () => {
    clearTimeout(timer); timer = 0;
    if (held) { endHold(); input.blur(); return; }
    if (down) { down = false; input.focus(); } // 点了一下：默认的聚焦被下面的 touchstart 拦掉了，这里补上
  });
  input.addEventListener('pointercancel', () => { clearTimeout(timer); timer = 0; down = false; if (held) { held = false; dropHold(); } });
  input.addEventListener('contextmenu', (e) => { if (held || timer || ok()) e.preventDefault(); });
  input.addEventListener('touchstart', (e) => { if (ok()) e.preventDefault(); }, { passive: false });
  input.addEventListener('click', (e) => { if (held) { e.preventDefault(); input.blur(); held = false; } }, true);
}

// 平板还没有这种语言的本机识别包：请系统下载（系统自己弹确认和进度）
async function langSheet(l) {
  const nm = l === 'ja' ? T('日语') : T('中文');
  if (await ask({ title: T('还没有{0}识别包', nm), text: T('语音识别用的是平板自带的本机识别，要先下载{0}语音包。装好以后识别完全在平板上进行，不联网。点下载后由系统弹出确认，下载完再试一次。', nm), cancel: T('以后再说'), ok: T('下载{0}识别包', nm) })) askLangPack(l);
}
function askLangPack(l) {
  const err = V.download(LANGS[l].rec);
  toast(err ? T('下载不了：{0}', Tn(err)) : T('已交给系统下载，按系统提示操作'), !!err);
}
// 没有装在平板上的朗读声音
async function voiceSheet(l) {
  const nm = { ja: T('日语'), zh: T('中文'), en: T('英语') }[l] || l;
  if (await ask({ title: T('还没有{0}朗读声音', nm), text: T('平板上没有装{0}的离线声音，所以没念出来。到系统的“文字转语音”设置里，点 Google 语音服务旁边的齿轮，选“安装语音数据”，下载{0}。', nm), cancel: T('以后再说'), ok: T('打开设置') })) N.ttsSettings();
}

// ---------- 发送与生成 ----------
const stored = (c) => JSON.parse(JSON.stringify(c, (k, v) => (k === 'pending' || k === 'wait' ? undefined : v)));
async function save(c) { c.updated = Date.now(); try { await put('chats', stored(c)); } catch (e) { toast(T('保存失败：{0}', e.message), true); } }

// 还没有对话就新建一个；没标题就用第一句话
function ensureChat(text) {
  if (!cur) {
    cur = { id: uid(), title: '', roleId: draftRole, think: cfg.think, created: Date.now(), updated: Date.now(), messages: [] };
    chats.push(cur); localStorage.setItem('cur', cur.id);
  }
  if (!cur.title) cur.title = text.replace(/\s+/g, ' ').slice(0, 24);
  return cur;
}

// said：按住说话直接发的那句；不给就发输入框里的
async function send(said) {
  const text = said || input.value.trim();
  if (!text && !images.length) { input.focus(); return; }
  if (images.length && blind()) { toast(T(NO_VISION), true); return; } // 选好图以后又换了模型：留在输入框里
  hush(); setHint(''); polishing++;
  const c = ensureChat(text || T('图片'));
  const um = { role: 'user', text, time: Date.now() };
  if (images.length) um.images = images;
  if (quote) um.quote = quote;
  if (!said) input.value = '';
  images = []; quote = null; grow();
  if (gen) { waiting.push({ chatId: c.id, um }); renderComposer(); renderChat(true); return; } // 上一个回答还没完：排队
  c.messages.push(um); renderComposer();
  if (!cfg.web && N.fetch && urlsIn(text).length) toast(T('想让 AI 读网址里的内容，请先点亮输入框旁边的地球（联网）'));
  await save(c);
  renderChat(true);
  generate(c);
}
// 把排队的话放回输入框
function takeBack(q) {
  waiting = waiting.filter((x) => x !== q);
  input.value = [input.value.trim(), q.um.text].filter(Boolean).join('\n');
  images = [...images, ...(q.um.images || [])]; if (q.um.quote) quote = q.um.quote;
  grow(); renderComposer(); renderChat();
}
// 一轮做完：把同一个对话里排队的话一起发出去
async function nextQueued() {
  if (gen || !waiting.length || call) return;
  const c = chats.find((x) => x.id === waiting[0].chatId);
  const id = waiting[0].chatId, mine = waiting.filter((q) => q.chatId === id);
  waiting = waiting.filter((q) => q.chatId !== id);
  if (!c) return nextQueued();
  c.messages.push(...mine.map((q) => q.um));
  await save(c);
  if (gen) return; // 存的这一下里又开始了别的（几乎不会）：话已经在对话里，不会丢
  generate(c);
}
function regen() {
  if (gen || !cur) return;
  const last = cur.messages[cur.messages.length - 1];
  if (last && last.role === 'assistant') cur.messages.pop();
  generate(cur);
}
function stopGen() { if (gen) gen.ctl.abort(); }

// 粗算 token：汉字约 0.7 个，其他字符约 0.3 个，一张图约 1000 个
const est = (m) => [...(m.text || '') + (m.quote || '')].reduce((n, ch) => n + (ch.charCodeAt(0) > 0x2e80 ? 0.7 : 0.3), 0) + (m.images ? m.images.length * 1000 : 0) + 8;

// extra 附加的系统提示词；tail 接在最后一句话后面的要求（只发给模型，不显示也不保存）
function buildMessages(c, extra, tail, reserve = 0, ja = false) {
  const room = 16384 /* 引擎默认的上下文长度 */ - cfg.maxTokens - 300 - reserve;
  const hist = c.messages.filter((m) => !m.error && (m.role === 'user' || m.text));
  // 最近一次读过的网页跟着当时那句话走，接着追问时模型还看得到
  const pi = c.messages.findLastIndex((m) => m.pages), pages = pi > 0 ? c.messages[pi].pages : null, asked = pages && c.messages[pi - 1];
  const extraEst = pages ? est({ text: pages.map((p) => p.text).join(''), images: pages.flatMap((p) => p.images || []) }) + 200 : 0;
  let used = 0, from = hist.length;
  for (let k = hist.length - 1; k >= 0; k--) { used += est(hist[k]) + (hist[k] === asked ? extraEst : 0); if (used > room && k < hist.length - 1) break; from = k; }
  const lastImgUser = (() => { let n = 0; for (let k = hist.length - 1; k >= 0; k--) if (hist[k].images) { n++; if (n > 2) return k; } return -1; })();
  const msgs = [];
  const r = roleOf(c);
  const sys = [r && r.prompt.trim(), extra].filter(Boolean).join('\n\n');
  if (sys) msgs.push({ role: 'system', content: sys });
  hist.slice(from).forEach((m, k) => {
    if (m.role === 'assistant') { msgs.push({ role: 'assistant', content: m.text }); return; }
    let t = (m.quote ? `> ${m.quote.replace(/\n/g, '\n> ')}\n\n` : '') + (m.text || (m.images ? T('请看图。') : '')) + (tail && from + k === hist.length - 1 ? '\n\n' + tail : '');
    // 只带最近两条消息里的图：图多了占上下文也更慢
    const shots = m.images && from + k > lastImgUser && engine.vision ? [...m.images] : [];
    if (m === asked) {
      t = pagesText(pages, t, ja, engine.vision);
      if (engine.vision) shots.unshift(...pages.flatMap((p) => (p.images || []).map((x) => x.src)));
    }
    if (shots.length)
      msgs.push({ role: 'user', content: [...shots.map((url) => ({ type: 'image_url', image_url: { url } })), { type: 'text', text: t }] });
    else msgs.push({ role: 'user', content: t });
  });
  return { msgs, dropped: from };
}

// 一直在重复：看最后一段里不重样的片段占多少。正常文字在 0.8 以上，原地打转的很低。
// 短的那档抓“同一句话念个不停”，长的那档抓“同一套推理来回绕”
function looping(text) {
  if ((text.match(/```/g) || []).length % 2) return false; // 代码里本来就有很多重复的行
  const t = text.slice(-4000).replace(/[\s|\-*#=_─]+/g, '');
  return [[600, 0.15], [2000, 0.25]].some(([n, low]) => {
    if (t.length < n) return false;
    const s = t.slice(-n), g = new Set(); for (let i = 0; i + 10 <= n; i++) g.add(s.slice(i, i + 10));
    return g.size / (n - 9) < low;
  });
}

// 逐条取回流式数据。请求由安卓端发出（见 Engine.chat）；停止时抛 AbortError
const chatQ = new Map(); let chatId = 0;
window.onChat = (id, type, text) => { const q = chatQ.get(id); if (q) { q.items.push([type, text]); q.wake(); } };
async function* streamChat(body, signal) {
  const id = ++chatId; const q = { items: [], wake() {} }; chatQ.set(id, q); let over = false;
  const stop = () => { N.abort(id); q.wake(); };
  signal.addEventListener('abort', stop);
  try {
    N.chat(id, JSON.stringify(body));
    for (;;) {
      if (signal.aborted) throw new DOMException('stopped', 'AbortError');
      if (!q.items.length) { await new Promise((r) => (q.wake = r)); continue; }
      const [type, text] = q.items.shift();
      over = type !== 'data' && (type === 'end' || type === 'error');
      if (type === 'end') return;
      if (type === 'error') throw new Error(text === 'connect' ? notReady() : text);
      yield text;
    }
  } finally { chatQ.delete(id); signal.removeEventListener('abort', stop); if (!over && !signal.aborted) N.abort(id); } // 没读完就不要了：让引擎也停
}

// opt（语音通话用）：call、system 附加的系统提示词、tail 最后一句的附加要求、onText(新增的字, 全文)
async function generate(c, opt = {}) {
  const m = { role: 'assistant', text: '', think: '', pending: true, time: Date.now() };
  c.messages.push(m);
  const ctl = new AbortController();
  gen = { chatId: c.id, ctl, msg: m, call: !!opt.call };
  const live = () => cur && cur.id === c.id;
  let bubble = null;
  const redraw = () => {
    if (!live()) return;
    if (!bubble || !bubble.isConnected) { renderChat(); bubble = list.querySelector('.msg.bot.live .bubble'); return; }
    fillBot(bubble, m); stick.follow(); renderHeader();
  };
  redraw(); updateSend(); renderChatList();
  let raf = 0; const soon = () => { if (!raf) raf = setTimeout(() => { raf = 0; redraw(); }, 50); };
  try {
    await waitReady(() => { m.wait = builtin() ? T('正在载入模型…') : T('正在连接模型…'); soon(); });
    m.wait = '';
    if (!engine.vision && ((c.messages.at(-2) || {}).images || []).length) throw new Error(NO_VISION + '，再重新生成');
    const web = !!cfg.web && !!N.fetch;
    const ja = opt.call ? cfg.voiceLang === 'ja' : uiLang === 'ja';
    // 话里有网址就先打开读好；说“继续读”就接着上次没读完的
    let tail = opt.tail;
    if (!opt.call) {
      const run = []; for (let k = c.messages.length - 2; k >= 0 && c.messages[k].role === 'user'; k--) run.unshift(c.messages[k]);
      const urls = [...new Set(run.flatMap((x) => urlsIn(x.text)))];
      const before = c.messages.slice(0, -1).findLast((x) => x.pages);
      const again = !urls.length && before && goOn((run.at(-1) || {}).text || '') && before.pages.find((p) => readTo(p) < p.total || (engine.vision && p.seen < p.last));
      if (web && run.length && (urls.length || again)) {
        const mine = run.reduce((n, x) => n + est(x), 0);
        await openGiven(m, urls, again, { signal: ctl.signal, onChange: soon,
          tokens: Math.max(1500, Math.min(7000, 16384 - cfg.maxTokens - 300 - 2700 - mine)),
          pics: engine.vision && N.fetchImage ? Math.max(0, PICS - run.reduce((n, x) => n + (x.images || []).length, 0)) : 0 });
      } else if (!web && urls.length) tail = [tail, ja ? '（アプリはこの URL を開いていません。内容は推測しないでください。）' : '（App 没有打开这个网址，不要猜里面的内容。）'].filter(Boolean).join('\n');
    }
    // 查到的资料也占上下文：给它留出地方。带着网页正文时少留一些
    const budget = opt.call ? WEB_BUDGET.call : c.messages.some((x) => x.pages) ? 1500 : WEB_BUDGET.chat;
    const { msgs } = buildMessages(c, [opt.system, web && webPrompt(ja)].filter(Boolean).join('\n\n'), tail, web ? Math.max(budget, opt.call ? WEB_BUDGET.chat : 0) + 400 : 0, ja);
    // 带着网页正文时，剩多少地方就让模型接着读多少
    let left = budget, steps = 0;
    if (!opt.call && budget < WEB_BUDGET.chat) left = Math.max(1000, Math.min(WEB_BUDGET.chat, 16384 - cfg.maxTokens - 900 - msgs.reduce((n, x) => n + (typeof x.content === 'string' ? est({ text: x.content }) : x.content.reduce((k, y) => k + (y.text ? est({ text: y.text }) : 1000), 0)), 0)));
    const allow = web ? knownUrls(c) : null;
    const think = !!c.think && !opt.call; // 通话时不开思考，免得等太久
    const body = {
      messages: msgs, stream: true, cache_prompt: true,
      max_tokens: opt.call ? 600 : cfg.maxTokens,
      temperature: think ? 1.0 : cfg.temp, top_p: think ? 0.95 : 0.8, top_k: 20, min_p: 0,
      presence_penalty: cfg.antiRepeat ? 1.5 : 0, // 开了会慢约 6%（实测 18.2 对 19.4）
      chat_template_kwargs: { enable_thinking: think },
      timings_per_token: false,
    };
    if (web) body.tools = WEB_TOOLS;
    for (let round = 0; ; round++) {
      const tools = [], textAt = m.text.length, thinkAt = m.think.length; let seen = m.text.length + m.think.length;
      for await (const data of streamChat(body, ctl.signal)) {
        if (data === '[DONE]') continue;
        let j; try { j = JSON.parse(data); } catch { continue; }
        if (j.error) throw new Error(j.error.message || '模型出错了');
        const d = j.choices && j.choices[0] && j.choices[0].delta;
        if (d) { if (d.reasoning_content) m.think += d.reasoning_content; if (d.content) { m.text += d.content; if (opt.onText) opt.onText(d.content, m.text); } }
        for (const x of (d && d.tool_calls) || []) { const t = tools[x.index || 0] ||= { id: '', name: '', args: '' }; if (x.id) t.id = x.id; if (x.function) { t.name += x.function.name || ''; t.args += x.function.arguments || ''; } }
        if (j.timings) { m.speed = j.timings.predicted_per_second; m.tokens = j.timings.predicted_n; }
        if (j.choices && j.choices[0] && j.choices[0].finish_reason === 'length') m.cut = true;
        soon();
        if (m.text.length + m.think.length - seen > 100) { // 每多出 100 来个字查一次
          seen = m.text.length + m.think.length;
          if (looping(m.text.length > textAt ? m.text.slice(textAt) : m.think.slice(thinkAt))) { m.loop = true; break; }
        }
      }
      const calls = tools.filter((t) => t && t.name);
      if (!web || !calls.length || m.cut || m.loop || round > WEB_ROUNDS) break;
      const said = m.text.slice(textAt);
      if (!opt.call) m.text = m.text.slice(0, textAt); // 查之前的过场话不留在回答里；通话里已经念出来了，留着
      calls.forEach((t, k) => { t.id = t.id || `call_${round}_${k}`; });
      msgs.push({ role: 'assistant', content: said, ...(m.think.length > thinkAt ? { reasoning_content: m.think.slice(thinkAt) } : {}), tool_calls: calls.map((t) => ({ id: t.id, type: 'function', function: { name: t.name, arguments: t.args || '{}' } })) });
      if (opt.onTool) opt.onTool(said);
      for (const t of calls) {
        let out;
        if (round >= WEB_ROUNDS || steps >= WEB_STEPS || left < 500) out = '已经查了好几次，不能再查了。请根据已经查到的内容直接回答。';
        else {
          steps++; const step = { q: '' }; (m.web ||= []).push(step); soon();
          let args = {}; try { args = JSON.parse(t.args || '{}'); } catch { /* 当作没有参数 */ }
          out = await runTool(t.name, args, step, { signal: ctl.signal, short: !!opt.call, allow, left, pages: m.pages, onChange: soon });
          const [cut, n] = clip(out, left); out = cut; left -= n;
          step.done = true; soon();
        }
        msgs.push({ role: 'tool', tool_call_id: t.id, content: out });
      }
      if (m.think) m.think += '\n\n';
    }
    if (m.loop && !opt.call) m.text += '\n\n' + T(m.text ? '（一直在重复，自动停了。可以重新生成，或在设置里打开“减少重复”。）' : '（思考一直在原地打转，自动停了。可以关掉思考再问，或把问题拆小一点。）');
    else if (m.cut && !opt.call) m.text += '\n\n' + T('（达到最长回答长度，停了。可以在设置里调大。）');
    const gap = m.text && pagesNote(m, engine.vision); if (gap) m.text += '\n\n' + T('（{0}。）', gap);
  } catch (e) {
    if (e.name === 'AbortError') {
      if (opt.call && !m.text) c.messages.pop(); // 通话里还没开口就被打断：不留空回答
      else if (!m.text && !m.think) m.text = T('（已停止）');
    }
    else m.error = e.message;
  }
  if (m.web && !m.text && !m.error) m.text = T('（没有答出来，可以重新生成一次）');
  delete m.pending; delete m.wait; delete m.loop;
  if (!m.think) delete m.think;
  if (m.web) { m.web = m.web.filter((w) => w.done); if (!m.web.length) delete m.web; }
  gen = null; clearTimeout(raf);
  await save(c);
  // 没在看这个对话时答完了：列表和底栏亮橙点
  if (!opt.call && (!live() || !chatShown() || document.hidden)) c.unread = true;
  if (c.unread) put('chats', stored(c)).catch(() => {});
  if (live()) renderChat(); updateSend(); renderChatList();
  if (m.error) { // 连不上之类：排队的话别接着撞，放回输入框
    for (const q of waiting.filter((x) => x.chatId === c.id && live())) takeBack(q);
  } else setTimeout(nextQueued, 0);
  return m;
}

document.addEventListener('visibilitychange', () => {
  if (document.hidden || !cur || !cur.unread || !chatShown()) return;
  delete cur.unread; put('chats', stored(cur)).catch(() => {}); renderChatList();
});

// ---------- 顶栏按钮 ----------
$('btnThink').onclick = () => {
  if (cur) { cur.think = !cur.think; save(cur); } else { cfg.think = !cfg.think; saveCfg(); }
  renderHeader();
  toast((cur ? cur.think : cfg.think) ? T('思考模式开：先想再答，慢一些') : T('思考模式关'));
};
function setWeb(on) {
  set('web', on); renderWeb();
  toast(on ? T('联网开：需要时先查资料再答，搜索词会发给搜索网站') : T('联网关'));
}
function renderWeb() {
  $('btnWeb').classList.toggle('on', cfg.web); $('btnWeb').setAttribute('aria-pressed', String(!!cfg.web));
  $('btnWeb').replaceChildren(icon('globe'), cfg.web ? T('联网') : '');
  $('btnCallWeb').classList.toggle('on', cfg.web); $('btnCallWeb').setAttribute('aria-pressed', String(!!cfg.web));
}
$('btnWeb').onclick = () => setWeb(!cfg.web);
$('btnCallWeb').onclick = () => setWeb(!cfg.web);
$('status').onclick = () => (engine.state === 'ready' ? SETTINGS.model.open() : engineSheet());
$('btnMenu').onclick = () => cur && chatMenu(cur);
$('btnNew').onclick = () => (app.dataset.tab === 'role' ? editRole() : (setTab('chat'), newChat()));

// ---------- 弹出的菜单、角色 ----------
function menu(title, items) {
  const dlg = dialogBox(title, h('div', { class: 'set-list' }, items.map(([ic, text, fn, cls]) => h('button', { class: cls || '', onclick: () => { dlg.close(); fn(); } }, icon(ic), h('span', {}, text)))));
}
function chatMenu(c) {
  menu(c.title || T('新对话'), [
    ['pencil', T('重命名'), async () => {
      const t = await ask({ title: T('重命名'), input: true, value: c.title || '', ok: T('保存') });
      if (t) { c.title = t; await save(c); renderHeader(); renderChatList(); }
    }],
    ['copy', T('复制整段对话'), () => copy(c.messages.map((m) => (m.role === 'user' ? T('我：') : T('模型：')) + (m.text || '')).join('\n\n'))],
    ['trash', T('删除对话'), async () => {
      if (await ask({ title: T('删除对话'), text: T('删除「{0}」？删了不能恢复。', c.title || T('新对话')), slide: T('滑到右边删除') })) deleteChat(c);
    }, 'danger'],
  ]);
}
async function deleteChat(c) {
  waiting = waiting.filter((q) => q.chatId !== c.id);
  if (gen && gen.chatId === c.id) { stopGen(); for (let i = 0; gen && i < 60; i++) await new Promise((r) => setTimeout(r, 50)); } // 等它收尾存完，不然会又存回来
  await del('chats', c.id);
  chats = chats.filter((x) => x.id !== c.id);
  if (cur && cur.id === c.id) { cur = null; renderChat(true); renderComposer(); showList(); }
  renderChatList(); toast(T('已删除'));
}
function renderRoles() {
  const box = $('roleList'); box.textContent = '';
  if (!roles.length) box.append(h('div', { class: 'empty' }, T('还没有角色。点右上角的 ＋ 建一个。角色就是一段系统提示词，比如“你是一个说话简洁的中文助手”，开新对话时可以选。')));
  for (const r of roles) {
    box.append(h('button', { class: 'ws', onclick: () => roleMenu(r) }, icon('bot'),
      h('span', { class: 'col' }, h('span', { class: 'nm' }, r.name), h('span', { class: 'sub' }, r.prompt.replace(/\s+/g, ' ').slice(0, 80))), icon('chevronRight')));
  }
}
function roleMenu(r) {
  menu(r.name, [
    ['chat', T('用这个角色开新对话'), () => { setTab('chat'); newChat(r.id); }],
    ['pencil', T('编辑'), () => editRole(r)],
    ['trash', T('删除'), async () => {
      if (!(await ask({ title: T('删除角色'), text: T('删除角色「{0}」？用过它的对话还在，只是不再带这段提示词。', r.name), slide: T('滑到右边删除') }))) return;
      await del('roles', r.id); roles = roles.filter((x) => x.id !== r.id); renderRoles(); renderChat();
    }, 'danger'],
  ]);
}
function editRole(r) {
  const name = h('input', { placeholder: T('简洁助手'), autocomplete: 'off', maxlength: 40 }); name.value = r ? r.name : '';
  const prompt = h('textarea', { rows: 6, placeholder: T('你是一个说话简洁的中文助手，回答先给结论。') }); prompt.value = r ? r.prompt : '';
  const dlg = h('dialog', {}, h('h3', {}, r ? T('编辑角色') : T('新建角色')),
    h('div', { class: 'dlg-body' }, h('label', {}, T('名字'), name), h('label', {}, T('系统提示词'), prompt)),
    h('div', { class: 'dlg-actions' }, h('button', { class: 'ghost', onclick: () => dlg.close() }, T('取消')),
      h('button', { class: 'primary', onclick: async () => {
        if (!name.value.trim()) { toast(T('起个名字'), true); return; }
        const v = r || { id: uid(), created: Date.now() };
        v.name = name.value.trim(); v.prompt = prompt.value;
        await put('roles', v); if (!r) roles.push(v);
        dlg.close(); renderRoles(); renderChat();
      } }, r ? T('保存') : T('创建'))));
  closable(dlg); document.body.append(dlg); dlg.showModal(); name.focus();
}

// ---------- 设置：底栏「设置」是一个列表，每项点开一个面板 ----------
const set = (k, v) => { cfg[k] = v; saveCfg(); };
function sw(on, fn) { const b = h('button', { class: 'switch' + (on ? ' on' : ''), role: 'switch', 'aria-checked': String(!!on), onclick: () => { const v = b.classList.toggle('on'); b.setAttribute('aria-checked', String(v)); fn(v); } }); return b; }
function srow(label, sub, ...ctrl) { return h('div', { class: 'set-row' }, h('div', { class: 'lbl' }, label, sub ? h('small', {}, sub) : null), ...ctrl); }
function select(opts, val, fn) {
  const s = h('select', { onchange: () => fn(s.value) });
  for (const [v, t] of opts) s.append(h('option', { value: v, selected: String(v) === String(val) }, t));
  return s;
}
let setDlg = null;
function themeCard(t, on, pick) {
  const c = t.c;
  return h('button', { type: 'button', class: `theme-card${on ? ' on' : ''}`, 'aria-pressed': String(on), onclick: () => pick(t.id) },
    h('span', { class: 'tc-prev', style: `background:${c.bg};border-color:${c.line}` },
      h('span', { class: 'tc-side', style: `background:${c.panel};border-color:${c.line}` },
        h('i', { style: `background:${c.muted}` }), h('i', { style: `background:${c.muted};width:60%` }), h('i', { style: `background:${c.accent};width:45%` })),
      h('span', { class: 'tc-main' }, h('i', { style: `background:${c.text}` }), h('i', { style: `background:${c.muted};width:70%` }), h('b', { style: `background:${c.bubble}` }))),
    h('span', { class: 'tc-name' }, T(t.name)));
}
// 说话的声音：姐姐（平板上合成）或系统声音。通话和朗读都用它
const SAMPLE = { zh: '你回来啦，今天也辛苦了。先坐下歇一会儿，慢慢说，我听着呢。', ja: 'おかえりなさい。今日も一日、おつかれさま。ゆっくりでいいから、聞かせてね。' };
const voiceName = (x) => (x.mine ? x.name.replace(/^我的声音(?= \d+$)/, T('我的声音')) : T(x.name)); // 自动起的名字跟着界面语言
const voiceSoon = () => setTimeout(() => { readEngine(); lastEngine = ''; if (setDlg) setDlg.redraw(); pollSoon(); }, 60);
const trySay = (l) => { hush(); V.hush(); V.part(SAMPLE[l], l, 0); };
// 设置 → 语音：自带的识别（Nano）。系统识别仍管边说边出字和判断说完没有
function earRows() {
  const e = engine.ear; if (!e) return [];
  const mb = Math.round(e.bytes / 1e6), act = (label, fn, cls) => h('button', { class: cls || '', onclick: () => { fn(); voiceSoon(); } }, label), part = !e.have && e.fraction > 0;
  const rm = () => h('button', { class: 'danger', onclick: async () => {
    if (!(await ask({ title: T('删除识别模型'), text: T('删掉后改用系统识别。要用得重新下载 {0} MB。', mb), slide: T('滑到右边删除') }))) return;
    N.removeEar(); voiceSoon();
  } }, T('删除…'));
  const get = async () => {
    if (!part && !(await ask({ title: T('下载 {0}', 'Transcribe Nano'), text: T('共 {0} MB，来自 Hugging Face。识别在平板上做，声音不出平板。', mb), ok: T('下载') }))) return;
    N.downloadEar(true); voiceSoon();
  };
  return [
    srow(T('语音识别'), e.downloading ? T('正在下载，别离开话匣子') : e.have ? T(e.on ? '在平板上识别，不联网。中日混说也能听懂，用的时候约占 0.7 GB 内存' : '现在只用系统识别') : T(part ? '下载了一半，可以接着下' : '下载后听得更准，尤其是中日混说和周围有声音时'),
      e.have ? select([['1', 'Transcribe Nano'], ['0', T('系统识别')]], e.on ? '1' : '0', (x) => { N.useEar(x === '1'); voiceSoon(); }) : null,
      e.downloading ? act(T('暂停'), () => N.downloadEar(false)) : e.have ? rm() : h('button', { onclick: get }, T(part ? '继续' : '下载'))),
    e.downloading ? h('div', { class: 'dl' }, h('progress', { id: 'earProg', max: 1, value: e.fraction || 0 })) : null,
    e.downErr ? h('div', { class: 'note bad' }, T(e.downErr)) : null,
    e.on && e.have && e.error ? h('div', { class: 'note bad' }, T(e.error)) : null,
  ].filter(Boolean);
}
function voiceRows() {
  const v = engine.voice; if (!v) return [];
  const mine = v.on && v.have, err = v.on && v.error, list = v.list || [], own = list.filter((x) => x.mine);
  const one = (l) => srow(T(l === 'ja' ? '日语声音' : '中文声音'), null,
    mine ? select(list.filter((x) => x.lang === l).map((x) => [x.id, voiceName(x)]), v[l], (id) => { N.chooseVoice(id); trySay(l); voiceSoon(); }) : null,
    h('button', { onclick: () => trySay(l) }, T('试听')));
  const mb = Math.round(v.bytes / 1e6), part = !v.have && v.fraction > 0;
  const get = async () => {
    if (!part && !(await ask({ title: T('下载语音包'), text: T('共 {0} MB，来自 GitHub。里面有自带的声音，也能用录音做自己的声音。声音在平板上合成，不联网。', mb), ok: T('下载') }))) return;
    N.downloadVoice(true); voiceSoon();
  };
  const rm = async () => {
    if (!(await ask({ title: T('删除语音包'), text: T('删掉后改用系统声音。自己做的声音会留着，重新下载 {0} MB 后还能用。', mb), slide: T('滑到右边删除') }))) return;
    hush(); N.removeVoicePack(); voiceSoon();
  };
  const st = v.unpacking ? '下载好了，正在解开，等一会儿' : v.downloading ? '正在下载，别离开话匣子' : mine ? '在平板上合成，不联网。用的时候约占 0.2 GB 内存' : v.have ? '通话和朗读都用它' : part ? '下载了一半，可以接着下' : '现在用系统声音。下载语音包后更自然，还能做自己的声音';
  return [
    srow(T('说话的声音'), T(st),
      v.have ? select([['1', T('话匣子的声音')], ['0', T('系统声音')]], v.on ? '1' : '0', (x) => { hush(); N.useVoice(x === '1'); voiceSoon(); }) : null,
      v.unpacking ? null : v.downloading ? h('button', { onclick: () => { N.downloadVoice(false); voiceSoon(); } }, T('暂停')) : v.have ? h('button', { class: 'danger', onclick: rm }, T('删除…')) : v.can ? h('button', { onclick: get }, T(part ? '继续' : '下载')) : null),
    v.downloading ? h('div', { class: 'dl' }, h('progress', { id: 'voiceProg', max: 1, value: v.fraction || 0 })) : null,
    v.downErr ? h('div', { class: 'note bad' }, T(v.downErr)) : null,
    err ? h('div', { class: 'note bad' }, Tn(err)) : null,
    one('zh'), one('ja'),
    mine ? srow(T('录一个新声音'), T('念一句话，在平板上做成声音，不联网'), ...['zh', 'ja'].map((l) => h('button', { onclick: () => makeVoice(l) }, T(l === 'ja' ? '日语' : '中文')))) : null,
    mine ? srow(T('导入音频'), T('从音频或视频里截一段做成声音，不联网'), ...['zh', 'ja'].map((l) => h('button', { onclick: () => makeVoice(l, true) }, T(l === 'ja' ? '日语' : '中文')))) : null,
    ...(mine ? own : []).map((x) => srow(voiceName(x), T(x.lang === 'ja' ? '自己做的，日语' : '自己做的，中文'),
      h('button', { onclick: () => renameVoice(x) }, T('改名')),
      h('button', { class: 'danger', onclick: async () => {
        if (!(await ask({ title: T('删除声音'), text: T('删除“{0}”？删了不能恢复，要用得重新录。', voiceName(x)), slide: T('滑到右边删除') }))) return;
        N.removeVoice(x.id); voiceSoon();
      } }, T('删除…')))),
  ].filter(Boolean);
}
function renameVoice(x) {
  const name = h('input', { autocomplete: 'off', maxlength: 20 }); name.value = voiceName(x);
  const dlg = h('dialog', {}, h('h3', {}, T('改名')), h('div', { class: 'dlg-body' }, h('label', {}, T('名字'), name)),
    h('div', { class: 'dlg-actions' }, h('button', { class: 'ghost', onclick: () => dlg.close() }, T('取消')),
      h('button', { class: 'primary', onclick: () => { if (!name.value.trim()) { toast(T('起个名字'), true); return; } N.renameVoice(x.id, name.value.trim()); dlg.close(); voiceSoon(); } }, T('保存'))));
  closable(dlg); document.body.append(dlg); dlg.showModal(); name.focus();
}
// ---- 做一个新声音：录音，或从文件里截一段 → 听写出原文 → 做好就用上 ----
const makeErr = { ...voiceErr, short: '说话的部分太短了，至少要两秒', noisy: '周围太吵，或者离平板太远，换个安静的地方再录', unreadable: '这个文件读不出声音，换一个试试', left: '切走了，已取消' };
let onMakeStep = null, makeRound = 0;
window.onMake = (type, text) => { if (onMakeStep) onMakeStep(type, text); };
function makeVoice(l, file = false) {
  hush(); V.hush();
  const before = (engine.voice || {})[l], bar = h('i'), ja = l === 'ja';
  const dlg = dialogBox(T(file ? (ja ? '导入音频（日语）' : '导入音频（中文）') : ja ? '录一个新声音（日语）' : '录一个新声音（中文）'));
  const btn = (label, fn, cls) => h('button', { class: cls || '', onclick: fn }, label);
  const note = (t) => (t ? h('div', { class: 'note bad' }, t) : null), tip = (t) => h('p', { class: 'muted' }, t);
  const read = () => (file ? null : h('div', { class: 'make-line', lang: l }, N.makeLine(l)));
  const own = () => tip(T('只用自己的声音，或本人同意过的声音。'));
  let made = '', src = null, from = 0, len = 8, text = '', stage = 'home';
  const home = (bad) => { stage = 'home'; dlg.render(read(),
    tip(T(file ? '选一个音频或视频。最好是一个人说话、没有音乐和杂音的，截 5 到 8 秒就够。' : '找个安静的地方，离平板一两拳远，用平时说话的语气念完上面这句。声音会带上你念的语气。')), own(), note(bad),
    file ? btn(T(bad ? '换一个文件' : '选择文件'), () => N.makePick(l), 'primary make-go') : btn(T(bad ? '重新录' : '开始录音'), () => N.makeStart(l), 'primary make-go')); };
  const wait = (t) => dlg.render(read(), h('p', { class: 'make-wait' }, t));
  // 截取：点波形或拖滑块选从哪里开始、要多长
  const cutting = (bad) => {
    stage = 'cut';
    const bars = src.peaks.map((v) => h('i', { style: `height:${Math.max(4, v)}%` })), wave = h('div', { class: 'make-wave' }, ...bars);
    const fv = h('span', { class: 'val' }), lv = h('span', { class: 'val' }), last = Math.max(0, src.sec - 2);
    const fr = h('input', { type: 'range', min: 0, max: last, step: 0.1, value: from }), lr = h('input', { type: 'range', min: 2, max: 15, step: 0.5, value: len });
    const show = () => {
      from = +fr.value; len = +lr.value; fv.textContent = from.toFixed(1); lv.textContent = len.toFixed(1);
      bars.forEach((b, i) => { const t = (i + 0.5) / bars.length * src.sec; b.className = t >= from && t < from + len ? 'on' : ''; });
    };
    fr.oninput = lr.oninput = show;
    wave.onclick = (e) => { const r = wave.getBoundingClientRect(); fr.value = (e.clientX - r.left) / r.width * src.sec; show(); N.makePlay(from, len); };
    dlg.render(tip(T('点波形，或拖滑块，选出一个人清楚说话的一段。')), wave, src.cut ? tip(T('文件太长，只读了前 5 分钟。')) : null,
      srow(T('从第几秒开始'), null, fr, fv), srow(T('用几秒'), T('5 到 8 秒最像'), lr, lv), note(bad),
      h('div', { class: 'make-end' }, btn(T('换一个文件'), () => N.makePick(l)), btn(T('听这段'), () => N.makePlay(from, len)), btn(T('用这段'), () => N.makeUse(from, len), 'primary')));
    show();
  };
  const writing = (bad) => {
    stage = 'text';
    const box = h('textarea', { rows: 3, maxlength: 200, lang: l }); box.value = text; box.oninput = () => { text = box.value; };
    dlg.render(tip(T('这段声音里说的话。对照着听一遍，有错就改，一字不差做出来才像：')), box, note(bad || (text ? '' : T('没听出内容，请自己填上'))),
      h('div', { class: 'make-end' }, btn(T(file ? '重新截' : '重新录'), () => (file ? cutting() : home())), btn(T('听这段'), () => N.makePlay(-1, 0)),
        btn(T('做成声音'), () => { if (!/\p{L}/u.test(text)) { toast(T('先填上这段声音里说的话'), true); return; } N.makeText(text.trim()); }, 'primary')));
  };
  const failed = (t) => (stage === 'text' ? writing(t) : stage === 'cut' && src ? cutting(t) : home(t));
  const my = ++makeRound;
  onMakeStep = (type, got) => {
    if (type === 'recording') { bar.style.width = '0'; dlg.render(read(), h('div', { class: 'make-bar' }, bar), btn(T('念完了'), () => N.makeStop(), 'primary make-go')); }
    else if (type === 'level') bar.style.width = `${got}%`;
    else if (type === 'opening') wait(T('正在读文件…'));
    else if (type === 'opened') {
      src = JSON.parse(got);
      const k = src.peaks.findIndex((v) => v > 15); from = Math.max(0, Math.min(src.sec - 2, k / src.peaks.length * src.sec - 0.2)); len = 8; // 先停在开始有声音的地方
      cutting();
    }
    else if (type === 'checking') wait(T('正在听写…'));
    else if (type === 'text') { text = got; writing(); }
    else if (type === 'making') wait(T('正在做声音，约几秒…'));
    else if (type === 'failed') { if (stage === 'home' && !file) { text = text || N.makeLine(l); stage = 'text'; } failed(T('没做成：{0}', Tn(got))); }
    else if (type === 'error') { if (['left', 'unreadable'].includes(got)) stage = 'home'; failed(T(makeErr[got] || '语音识别出错：{0}', got)); }
    else if (type === 'done') {
      made = got; N.chooseVoice(made); readEngine(); trySay(l);
      const x = ((engine.voice || {}).list || []).find((y) => y.id === made) || { name: '' }, name = h('input', { autocomplete: 'off', maxlength: 20 }); name.value = voiceName(x);
      dlg.render(h('p', {}, T('做好了，已经用上。听听像不像：')), h('label', {}, T('名字'), name),
        h('div', { class: 'make-end' }, btn(T('再听一遍'), () => trySay(l)), btn(T(file ? '不满意，重新截' : '不满意，重新录'), () => { V.hush(); N.removeVoice(made); made = ''; if (before) N.chooseVoice(before); if (file) cutting(); else home(); }),
          btn(T('保存'), () => { if (name.value.trim() && name.value.trim() !== voiceName(x)) N.renameVoice(made, name.value.trim()); dlg.close(); }, 'primary')));
    }
  };
  home();
  dlg.addEventListener('close', () => { if (my !== makeRound) return; onMakeStep = null; N.makeCancel(); V.hush(); voiceSoon(); });
}
// 设置 → 模型：每个模型一行（下载、换用、删除）
function modelRow(m, act) {
  const b = engine.b, sel = b.sel === m.id, ok = engine.state === 'ready', busy = engine.state === 'loading', part = m.fraction > 0, name = modelLabel(m);
  const st = m.downloading ? T('正在下载，可以切走或息屏') : m.have ? (sel ? T(ok ? '正在用' : busy ? '正在载入…' : '没载入，不占内存') : T('已下载')) : part ? T('下载了一半，可以接着下') : T('没下载');
  const sub = [MODELS[m.id] ? T(MODELS[m.id][1]) : T('更新引擎后新增的'), `${gb(m.bytes)} GB`, T(m.vision ? '能看图' : '只聊文字')].join(' · ');
  const rm = () => h('button', { class: 'danger', onclick: async () => {
    if (!(await ask({ title: T('删除模型'), text: T('删除平板上的 {0}？对话还在，但要重新下载 {1} GB 才能用。', name, gb(m.bytes)), slide: T('滑到右边删除') }))) return;
    if (gen && sel) stopGen(); N.removeModel(m.id); lastEngine = '';
  } }, T('删除…'));
  const use = () => { if (gen) stopGen(); N.useModel(m.id); };
  const main = m.downloading ? act(T('暂停'), () => N.downloadModel(false, m.id))
    : m.have ? (!sel ? (busy ? null : act(T('用这个'), use, 'primary')) : ok ? act(T('释放内存'), () => { if (gen) stopGen(); N.stopEngine(); }) : busy ? null : act(T('载入'), () => N.startEngine(), 'primary'))
    : b.downloading ? null
    : h('button', { onclick: async () => {
      if (!part && !(await ask({ title: T('下载 {0}', name), text: T('共 {0} GB，来自 ModelScope。建议连 Wi-Fi，先关掉代理。', gb(m.bytes)), ok: T('下载') }))) return;
      N.downloadModel(true, m.id); readEngine(); lastEngine = ''; if (setDlg) setDlg.redraw(); pollSoon();
    } }, T(part ? '继续' : '下载'));
  return [srow(h('span', { class: sel && m.have ? 'on' : '' }, name), h('span', {}, st, h('br'), sub), ...[(m.have || part) && !m.downloading && !(sel && busy) ? rm() : null, main].filter(Boolean)),
    m.downloading || (part && !m.have) ? dlProg({ ...m, message: m.downloading ? b.message : '' }) : null];
}
// 设置 → 模型：引擎版本和更新。装好新的要重开才生效；新引擎出错会自动退回自带的
function engineRows(g, act) {
  const n = g.latest || {}, reopen = act(T('重新打开'), () => { if (gen) stopGen(); N.restartApp(); }, 'primary');
  const waiting = g.phase === 'checking' || g.phase === 'verifying' || g.phase === 'downloading';
  const sub = g.phase === 'ready' ? T('换好了，重新打开话匣子后生效') : g.phase === 'checking' ? T('正在查新版本…') : g.phase === 'downloading' ? T('正在下载新引擎，别离开话匣子') : g.phase === 'verifying' ? T('正在核对和安装…')
    : g.newer ? T('有新版 {0}，{1} MB', n.name, Math.round(n.bytes / 1e6)) + (g.bad ? ' · ' + T('上次试它出过错') : '') : n.name === g.name ? T('已经是最新的') : T(g.own ? '话匣子自带的' : '在话匣子里下载的');
  const get = async (v, note) => {
    if (await ask({ title: T('换成引擎 {0}', v.name), text: T('从 MobiInfer 官方发布页下载 {0} MB，核对作者签名后安装。模型和对话不受影响；新引擎出错会自动换回自带的。', Math.round(v.bytes / 1e6)) + (note ? `\n\n${note}` : ''), ok: T('下载') })) { N.updateEngine(v.name); readEngine(); lastEngine = ''; if (setDlg) setDlg.redraw(); pollSoon(); }
  };
  const go = () => get(n, (n.notes || '').replace(/\*\*|`/g, '').slice(0, 600));
  // 其他版本：下载过的直接换，没下载过的（点过“检查更新”才知道有哪些）先下载
  const rows = g.phase ? [] : (g.versions || []).filter((v) => v.name !== g.name && !(g.newer && v.name === n.name)).map((v) => srow(T('引擎 {0}', v.name),
    v.own ? T('话匣子自带的') : v.have ? T('下载过，可以直接换') : T('没下载，{0} MB', Math.round(v.bytes / 1e6)),
    v.have ? act(T('换成它'), () => N.selectEngine(v.name)) : h('button', { onclick: () => get(v) }, T('下载'))));
  return [srow(T('引擎 {0}', g.name || ''), g.phase ? sub : T('正在用') + ' · ' + sub, ...(g.phase === 'ready' ? [reopen] : waiting ? [] : [g.newer ? act(T('更新…'), go, 'primary') : act(T('检查更新'), () => N.checkEngine())])),
    g.phase === 'downloading' ? h('div', { class: 'dl' }, h('progress', { id: 'engProg', max: 1, value: g.fraction || 0 })) : null,
    g.error ? h('div', { class: 'note bad' }, T(g.error)) : null,
    g.notice ? h('div', { class: 'note bad' }, T('引擎 {0} 出错了，已换回自带的 {1}。', g.notice, g.bundled)) : null, ...rows];
}
const SETTINGS = {
  lang: { icon: 'languages', name: '界面语言', sub: () => (cfg.uiLang === 'auto' ? T('跟随系统') : uiLang === 'ja' ? '日本語' : '简体中文'), draw() {
    const pick = (v, label) => h('label', { class: `theme-mode${cfg.uiLang === v ? ' on' : ''}` },
      h('input', { type: 'radio', name: 'uiLang', checked: cfg.uiLang === v, onchange: () => { set('uiLang', v); applyUiLang(); } }), h('span', {}, h('b', {}, label)));
    // 语言名各用自己的文字写，看不懂当前语言的人也能找到
    return [h('div', { class: 'lang-modes' }, pick('auto', T('跟随系统')), pick('zh', '简体中文'), pick('ja', '日本語')), h('p', { class: 'muted' }, T('菜单和提示用哪种文字。说话用哪种语言在“语音”里选'))];
  } },
  theme: { icon: 'palette', name: '外观', sub: () => (cfg.theme === 'auto' ? T('跟随系统') : T(Themes.current().name)), draw(redraw) {
    const all = Themes.all, auto = cfg.theme === 'auto';
    const put1 = (k) => (id) => { set(k, id); applyTheme(); redraw(); };
    const grid = (l, sel, k) => h('div', { class: 'theme-grid' }, l.map((t) => themeCard(t, t.id === sel, put1(k))));
    const mode = (on, label, sub, v) => h('label', { class: `theme-mode${on ? ' on' : ''}` },
      h('input', { type: 'radio', name: 'themeMode', checked: on, onchange: () => put1('theme')(v) }), h('span', {}, h('b', {}, label), h('span', { class: 'muted' }, sub)));
    return [h('div', { class: 'theme-modes' }, mode(!auto, T('一直用一个'), T('不管白天晚上都是同一套'), Themes.current().id), mode(auto, T('跟随系统'), T('系统切到浅色/深色时自动换'), 'auto')),
      ...(auto ? [h('h4', {}, T('白天（系统浅色时）')), grid(all.filter((t) => !t.dark), cfg.lightTheme, 'lightTheme'), h('h4', {}, T('晚上（系统深色时）')), grid(all.filter((t) => t.dark), cfg.darkTheme, 'darkTheme')]
        : [grid(all, cfg.theme, 'theme')])];
  } },
  model: { icon: 'cpu', name: '模型', sub: () => (!builtin() ? (engine.state === 'ready' ? T('{0}，已连上', modelName(engine.model)) : T('没连上')) : engine.state === 'ready' ? T('{0}，已载入', modelName(engine.model)) : engineText()), draw() {
    const e = engine, ok = e.state === 'ready', b = e.b || {};
    const src = srow(T('模型由谁运行'), T('平时用内置的就行'), select([['builtin', T('内置')], ['mobiinfer', 'MobiInfer']], e.source, async (v) => {
      if (gen) stopGen(); N.setSource(v); readEngine(); lastEngine = ''; renderHeader(); setDlg.redraw();
    }));
    if (!builtin()) {
      const port = h('input', { type: 'number', min: 1024, max: 65535, value: e.port || 8080, onchange: () => { const p = +port.value; if (p >= 1024 && p <= 65535) N.setPort(p); else { toast(T('端口要在 1024 到 65535 之间'), true); port.value = e.port || 8080; } } });
      return [srow(ok ? modelName(e.model) : T('没连上'), ok ? T(e.vision ? '由 MobiInfer 运行，能看图' : '由 MobiInfer 运行') : e.installed === false ? T('没有安装 MobiInfer') : T('在 MobiInfer 里启动“本地 API 服务”后会自动连上'),
        h('button', { class: ok ? '' : 'primary', onclick: openEngine }, T('打开 MobiInfer'))),
      srow(T('接口端口'), T('和 MobiInfer 里填的一样，默认 8080'), port), src];
    }
    const act = (label, fn, cls) => h('button', { class: cls || '', onclick: () => { fn(); readEngine(); lastEngine = ''; setDlg.redraw(); pollSoon(); } }, label);
    const err = engineErr(), free = sw(b.free, (v) => { N.setFree(v); readEngine(); lastEngine = ''; });
    free.disabled = !!b.freeBusy;
    return [...(b.models || []).flatMap((m) => modelRow(m, act)), err ? h('div', { class: 'note bad' }, T(err)) : null,
      b.canFree === false ? srow(T('无限制'), T('这个模型没有“无限制”补丁')) : srow(T('无限制'), T('少拒绝、少回避。敏感的史实仍会编造，别当真'), free),
      srow(T('切走后释放内存'), T('模型很占内存。释放后再打开会自动载入'), select([[3, T('{0} 分钟', 3)], [10, T('{0} 分钟', 10)], [60, T('{0} 分钟', 60)], [0, T('不释放')]], e.release, (v) => N.setRelease(+v))),
      ...engineRows(b.engine || {}, act), src].filter(Boolean);
  } },
  answer: { icon: 'sliders', name: '回答', sub: () => T('温度 {0}，最长 {1}K', cfg.temp.toFixed(2), cfg.maxTokens / 1024), draw() {
    const tv = h('span', { class: 'val' }, cfg.temp.toFixed(2));
    return [srow(T('温度'), T('越高越有创意，越低越稳定'), h('input', { type: 'range', min: 0, max: 1.5, step: 0.05, value: cfg.temp, oninput: (ev) => { set('temp', +ev.target.value); tv.textContent = cfg.temp.toFixed(2); } }), tv),
      srow(T('最长回答'), null, select([[1024, '1K'], [2048, '2K'], [4096, '4K'], [8192, '8K']], cfg.maxTokens, (v) => set('maxTokens', +v))),
      srow(T('新对话默认开思考'), T('先想再答，更准但慢很多'), sw(cfg.think, (v) => { set('think', v); renderHeader(); })),
      srow(T('减少重复'), T('避免车轱辘话，可能会慢一点'), sw(cfg.antiRepeat, (v) => set('antiRepeat', v))),
      srow(T('显示速度'), T('每段回答下面显示生成速度'), sw(cfg.showSpeed, (v) => { set('showSpeed', v); renderChat(); }))];
  } },
  voice: { icon: 'mic', name: '语音', sub: () => (cfg.voiceLang === 'ja' ? T('说日语') : T('说中文')), draw() {
    return [srow(T('说哪种语言'), T('按住说话和语音通话都用它，通话中也能切换'), select(Object.entries(LANGS).map(([k, v]) => [k, v.name]), cfg.voiceLang, (v) => { set('voiceLang', v); updateSend(); })),
      ...earRows(),
      srow(T('识别语音包'), T('系统识别要用：边说边出字、判断说完没有。已经装过再点也没关系'), h('button', { onclick: () => askLangPack('zh') }, T('中文')), h('button', { onclick: () => askLangPack('ja') }, T('日语'))),
      ...voiceRows(),
      srow(T('系统朗读声音'), T('在系统设置里下载或更换'), h('button', { onclick: () => N.ttsSettings() }, T('打开')))];
  } },
  data: { icon: 'data', name: '数据', sub: () => T('{0} 个对话，都只存在这台平板上', chats.length), draw() {
    return [srow(T('删除全部对话'), T('角色和设置不受影响'), h('button', { class: 'danger', onclick: async () => {
      if (!chats.length) { toast(T('没有对话')); return; }
      if (!(await ask({ title: T('删除全部对话'), text: T('删除全部 {0} 个对话？删了不能恢复。', chats.length), slide: T('滑到右边删除') }))) return;
      waiting = []; stopGen(); for (let i = 0; gen && i < 60; i++) await new Promise((r) => setTimeout(r, 50));
      for (const c of chats) await del('chats', c.id);
      chats = []; cur = null; renderAll(); if (setDlg) setDlg.redraw(); toast(T('已删除'));
    } }, T('删除…')))];
  } },
};
for (const [go, s] of Object.entries(SETTINGS)) s.open = () => {
  const d = dialogBox(T(s.name)), title = d.querySelector('h3'), back = h('button', { type: 'button', class: 'ghost dlg-back', onclick: () => d.close() }, T('返回'));
  d.querySelector('.dlg-actions').remove();
  const head = h('div', { class: 'dlg-head' }); title.before(head); head.append(title, back);
  setDlg = { go, redraw: () => { title.textContent = T(s.name); back.textContent = T('返回'); d.render(s.draw(setDlg.redraw)); renderSettings(); } };
  setDlg.redraw();
  d.addEventListener('close', () => { setDlg = null; renderSettings(); });
};
// 换界面语言：不重新打开页面，正在生成的回答不受影响
function applyUiLang() {
  readUiLang(); translatePage(); setTab(app.dataset.tab); renderAll();
  if (setDlg) setDlg.redraw();
}
function renderSettings() {
  $('settings').replaceChildren(...Object.values(SETTINGS).map((s) => h('button', { onclick: s.open }, icon(s.icon), h('span', {}, T(s.name), h('small', {}, s.sub())), icon('chevronRight'))));
}

// ---------- 启动 ----------
function renderAll() { renderChatList(); renderRoles(); renderSettings(); renderChat(true); renderComposer(); }
(async function init() {
  for (const el of document.querySelectorAll('i[data-icon]')) el.replaceWith(icon(el.dataset.icon));
  try { db = await openDb(); chats = await getAll('chats'); roles = (await getAll('roles')).sort((a, b) => a.created - b.created); }
  catch (e) { toast(T('读不到保存的对话：{0}', e.message), true); }
  // 上次没生成完就关了：标一下
  for (const c of chats) for (const m of c.messages) if (m.role === 'assistant' && !m.text && !m.error) m.error = '（没生成完）';
  const last = localStorage.getItem('cur');
  cur = chats.find((c) => c.id === last) || null;
  readEngine();
  translatePage(); setTab('chat'); renderAll();
  if (wide() && cur) showChat();
  pollEngine();
})();
