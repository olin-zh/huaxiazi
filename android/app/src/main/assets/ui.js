'use strict';
// 界面小工具，从我另一个 App 搬来：建元素、确认框、滑动确认、贴底、底部弹窗。
// 原来是 ES 模块，这里的网页从 App 里直接打开（file://），模块加载不了，所以改成普通脚本。
function h(tag, attrs = {}, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v == null || v === false) continue;
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k === 'html') el.innerHTML = v;
    else if (k === 'class') el.className = v;
    else el.setAttribute(k, v === true ? '' : v);
  }
  for (const k of kids.flat()) if (k != null && k !== false) el.append(k instanceof Node ? k : String(k));
  return el;
}

let toastTimer;
function toast(msg, bad = false) {
  const t = document.getElementById('toast');
  t.textContent = msg;
  t.className = bad ? 'bad' : '';
  // 出现在输入框正上方，不挡输入框和按钮；没有输入框就在底栏上面居中
  const box = [...document.querySelectorAll('.composer')].find((c) => c.offsetParent);
  const r = box && box.getBoundingClientRect();
  t.style.bottom = r ? `${Math.round(innerHeight - r.top + 8)}px` : '';
  t.style.left = r ? `${Math.round(r.left + r.width / 2)}px` : '';
  t.style.maxWidth = r ? `${Math.round(r.width - 24)}px` : '';
  (document.querySelector('dialog[open]') || document.body).append(t); // 开着弹窗时放进弹窗里，不然会被挡住
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (t.hidden = true), bad ? 6000 : 2500);
}

// ---------- 滑动确认：拖到头才算，中途松手弹回 ----------
function slideConfirm(label, onDone) {
  const text = h('span', { class: 'slide-label' }, label);
  const thumb = h('button', { type: 'button', class: 'slide-thumb', 'aria-label': label, title: T('拖到最右边；键盘用 → 和 End') }, '›');
  const track = h('div', { class: 'slide' }, text, thumb);
  let x = 0, startX = null, startPos = 0, done = false;
  const max = () => track.clientWidth - thumb.offsetWidth - 6;
  const put = (v, animate) => {
    x = Math.max(0, Math.min(max(), v));
    thumb.classList.toggle('settle', !!animate);
    thumb.style.transform = `translateX(${x}px)`;
    text.style.opacity = String(1 - (x / Math.max(1, max())) * 0.9);
  };
  const finish = () => {
    if (done) return;
    done = true;
    put(max(), true);
    track.classList.add('done');
    thumb.textContent = '✓';
    onDone();
  };
  thumb.addEventListener('pointerdown', (e) => {
    if (done) return;
    startX = e.clientX;
    startPos = x;
    thumb.setPointerCapture(e.pointerId);
  });
  thumb.addEventListener('pointermove', (e) => {
    if (startX === null) return;
    put(startPos + e.clientX - startX, false);
    if (x >= max() - 1) { startX = null; finish(); }
  });
  const release = () => {
    if (startX === null) return;
    startX = null;
    if (x >= max() * 0.9) finish();
    else put(0, true);
  };
  thumb.addEventListener('pointerup', release);
  thumb.addEventListener('pointercancel', release);
  thumb.addEventListener('keydown', (e) => {
    if (done) return;
    if (e.key === 'ArrowRight') { e.preventDefault(); put(x + max() / 10, true); if (x >= max() - 1) finish(); }
    else if (e.key === 'ArrowLeft' || e.key === 'Home') { e.preventDefault(); put(e.key === 'Home' ? 0 : x - max() / 10, true); }
    else if (e.key === 'End') { e.preventDefault(); finish(); }
  });
  return track;
}

// ---------- 确认框（代替浏览器自带的 confirm / prompt） ----------
// ask({ title, text, ok, danger, slide, input, value, placeholder, body })
//   普通：resolve true / false
//   slide：危险操作，按钮换成"滑动确认"，resolve true / false
//   input：带输入框，resolve 输入的文字 / null
//   body：额外放一个元素（比如复选框），调用方自己读
function ask(o) {
  return new Promise((resolve) => {
    let result = o.input ? null : false;
    const field = o.input ? h('input', { placeholder: o.placeholder || '', autocomplete: 'off', spellcheck: 'false' }) : null;
    if (field) field.value = o.value || '';
    const close = (v) => { result = v; dlg.close(); };
    const okBtn = o.slide ? null : h('button', { type: 'button', class: o.danger ? 'danger-fill' : 'primary', onclick: () => close(field ? field.value.trim() : true) }, o.ok || T('确定'));
    const dlg = h('dialog', { class: o.wide ? 'ask-dlg wide' : 'ask-dlg' },
      o.title ? h('h3', {}, o.title) : null,
      o.text ? h('p', { class: 'ask-text' }, o.text) : null,
      o.inputFirst ? field : null,
      o.body || null,
      o.inputFirst ? null : field,
      o.slide ? slideConfirm(o.slide, () => setTimeout(() => close(true), 350)) : null,
      h('div', { class: 'dlg-actions' },
        h('button', { type: 'button', class: 'ghost', onclick: () => close(o.input ? null : false) }, o.cancel || T('取消')),
        okBtn,
      ),
    );
    if (field) field.addEventListener('keydown', (e) => { if (e.key === 'Enter' && !imeBusy(e)) { e.preventDefault(); okBtn.click(); } });
    closable(dlg);
    dlg.addEventListener('close', () => resolve(result));
    document.body.append(dlg);
    dlg.showModal();
    (field || okBtn || dlg.querySelector('.slide-thumb'))?.focus();
  });
}
// ---------- 分段切换：选中块滑到被选的那一项 ----------
function placePill(group) {
  const pill = group.querySelector('.seg-pill');
  if (!pill) return;
  const on = [...group.querySelectorAll('.on')].find((b) => !b.hidden && b.offsetWidth);
  if (!on || !group.offsetWidth) { pill.hidden = true; delete pill.dataset.placed; return; }
  const first = !pill.dataset.placed;
  pill.hidden = false;
  pill.classList.toggle('instant', first);
  pill.style.transform = `translateX(${on.offsetLeft}px)`;
  pill.style.width = `${on.offsetWidth}px`;
  pill.dataset.placed = '1';
}

// ---------- 聊天列表贴底 ----------
// 记住"你是不是在最底下"：只有你自己往上翻了才不跟。
// 不能用"新内容加进来之后离底多远"来判断：一次来一大段回复时会误以为你翻上去了。
function stickToBottom(list) {
  let stick = true;
  const toEnd = () => { list.scrollTop = list.scrollHeight; };
  // 往上翻远了，列表右下角冒出一个向下箭头，点一下回到最新消息
  const jump = document.createElement('button');
  jump.type = 'button';
  jump.className = 'jump-bottom';
  jump.append(icon('down'));
  jump.addEventListener('click', () => {
    stick = true;
    list.scrollTo({ top: list.scrollHeight, behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth' });
    jump.classList.remove('on');
  });
  const placeJump = () => {
    const far = list.scrollHeight - list.scrollTop - list.clientHeight > 300;
    if (far && list.parentElement) {
      if (jump.parentElement !== list.parentElement) {
        if (getComputedStyle(list.parentElement).position === 'static') list.parentElement.style.position = 'relative';
        list.after(jump);
      }
      // 贴着列表的下边（列表下面还有输入框，不能直接用 bottom）
      jump.style.top = `${list.offsetTop + list.clientHeight - 56}px`;
    }
    if (far) { jump.title = T('回到最新消息'); jump.setAttribute('aria-label', jump.title); }
    jump.classList.toggle('on', far);
  };
  list.addEventListener('scroll', () => { stick = list.scrollHeight - list.scrollTop - list.clientHeight < 40; placeJump(); }, { passive: true });
  // 列表变矮（底下冒出状态条、输入框变高）或从隐藏切回来时，贴底的继续贴底
  new ResizeObserver(() => { if (stick) toEnd(); placeJump(); }).observe(list);
  // 图片加载完会把内容撑高（不触发 scroll 也不改列表本身的大小）：贴底的继续贴底
  list.addEventListener('load', (e) => { if (stick && e.target.tagName === 'IMG') toEnd(); }, true);
  return {
    follow(force) {
      if (force) stick = true;
      if (stick) requestAnimationFrame(toEnd);
    },
  };
}

// ---------- 输入框跟着内容长高 ----------
// box-sizing 是 border-box，scrollHeight 不含边框：要加上边框，不然总差两像素，冒出滚动条。
// 没到最高时不要滚动条，到了最高才出一条细的。
function autoGrow(ta, max = 200) {
  ta.style.height = 'auto';
  const full = ta.scrollHeight + (ta.offsetHeight - ta.clientHeight);
  ta.style.height = `${Math.min(full, max)}px`;
  ta.style.overflowY = full > max ? 'auto' : 'hidden';
}

// ---------- 输入法 ----------
// 用中文输入法打英文时，第一下回车是“把字母上屏”，不能当成发送。
// Safari / App 里先结束输入（compositionend）再来回车的 keydown，这时 isComposing 已经是 false，
// 所以还要看 keyCode 229（输入法在处理）和“刚结束输入”这两种情况。
let composing = false;
let composeEndAt = 0;
document.addEventListener('compositionstart', () => { composing = true; }, true);
document.addEventListener('compositionend', () => { composing = false; composeEndAt = performance.now(); }, true);
// 输入法有时只发 compositionstart、不发 compositionend（切输入法、点别处、换窗口）：离开输入框时清掉，不然回车永远被当成「在选字」
document.addEventListener('focusout', () => { composing = false; }, true);
window.addEventListener('blur', () => { composing = false; });
const imeBusy = (e) => e.isComposing || e.keyCode === 229 || composing || performance.now() - composeEndAt < 100;

// ---------- 图标 ----------
// 来自 Lucide（ISC 许可，全文见文末），直接内嵌
const P = {
  plus: '<path d="M5 12h14"/><path d="M12 5v14"/>',
  x: '<path d="M18 6 6 18"/><path d="m6 6 12 12"/>',
  chevronRight: '<path d="m9 18 6-6-6-6"/>',
  palette: '<path d="M12 22a1 1 0 0 1 0-20 10 9 0 0 1 10 9 5 5 0 0 1-5 5h-2.25a1.75 1.75 0 0 0-1.4 2.8l.3.4a1.75 1.75 0 0 1-1.4 2.8z"/><circle cx="13.5" cy="6.5" r=".5" fill="currentColor"/><circle cx="17.5" cy="10.5" r=".5" fill="currentColor"/><circle cx="6.5" cy="12.5" r=".5" fill="currentColor"/><circle cx="8.5" cy="7.5" r=".5" fill="currentColor"/>',
  settings: '<path d="M9.671 4.136a2.34 2.34 0 0 1 4.659 0 2.34 2.34 0 0 0 3.319 1.915 2.34 2.34 0 0 1 2.33 4.033 2.34 2.34 0 0 0 0 3.831 2.34 2.34 0 0 1-2.33 4.033 2.34 2.34 0 0 0-3.319 1.915 2.34 2.34 0 0 1-4.659 0 2.34 2.34 0 0 0-3.32-1.915 2.34 2.34 0 0 1-2.33-4.033 2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051a2.34 2.34 0 0 0 3.319-1.915"/><circle cx="12" cy="12" r="3"/>',
  mic: '<path d="M12 19v3"/><path d="M19 10v2a7 7 0 0 1-14 0v-2"/><rect x="9" y="2" width="6" height="13" rx="3"/>',
  volume: '<path d="M11 4.702a.705.705 0 0 0-1.203-.498L6.413 7.587A1.4 1.4 0 0 1 5.416 8H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.416a1.4 1.4 0 0 1 .997.413l3.383 3.384A.705.705 0 0 0 11 19.298z"/><path d="M16 9a5 5 0 0 1 0 6"/><path d="M19.364 18.364a9 9 0 0 0 0-12.728"/>',
  arrowUp: '<path d="m5 12 7-7 7 7"/><path d="M12 19V5"/>',
  square: '<rect width="18" height="18" x="3" y="3" rx="2"/>',
  check: '<path d="M20 6 9 17l-5-5"/>',
  down: '<path d="M12 5v14"/><path d="m19 12-7 7-7-7"/>',
  bot: '<path d="M12 8V4H8"/><rect width="16" height="12" x="4" y="8" rx="2"/><path d="M2 14h2"/><path d="M20 14h2"/><path d="M15 13v2"/><path d="M9 13v2"/>',
  loader: '<path d="M21 12a9 9 0 1 1-6.219-8.56"/>',
  phone: '<path d="M13.832 16.568a1 1 0 0 0 1.213-.303l.355-.465A2 2 0 0 1 17 15h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2A18 18 0 0 1 2 4a2 2 0 0 1 2-2h3a2 2 0 0 1 2 2v3a2 2 0 0 1-.8 1.6l-.468.351a1 1 0 0 0-.292 1.233 14 14 0 0 0 6.392 6.384"/>',
  phoneOff: '<path d="M10.1 13.9a14 14 0 0 0 3.732 2.668 1 1 0 0 0 1.213-.303l.355-.465A2 2 0 0 1 17 15h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2 18 18 0 0 1-12.728-5.272"/><path d="M22 2 2 22"/><path d="M4.76 13.582A18 18 0 0 1 2 4a2 2 0 0 1 2-2h3a2 2 0 0 1 2 2v3a2 2 0 0 1-.8 1.6l-.468.351a1 1 0 0 0-.292 1.233 14 14 0 0 0 .244.473"/>',
  reply: '<polyline points="9 17 4 12 9 7"/><path d="M20 18v-2a4 4 0 0 0-4-4H4"/>',
  micOff: '<path d="M12 19v3"/><path d="M15 9.34V5a3 3 0 0 0-5.68-1.33"/><path d="M16.95 16.95A7 7 0 0 1 5 12v-2"/><path d="M18.89 13.23A7 7 0 0 0 19 12v-2"/><path d="m2 2 20 20"/><path d="M9 9v3a3 3 0 0 0 5.12 2.12"/>',
  chat: '<path d="M7.9 20A9 9 0 1 0 4 16.1L2 22Z"/>',
  copy: '<rect width="14" height="14" x="8" y="8" rx="2" ry="2"/><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/>',
  redo: '<path d="M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8"/><path d="M21 3v5h-5"/>',
  pencil: '<path d="M21.174 6.812a1 1 0 0 0-3.986-3.987L3.842 16.174a2 2 0 0 0-.5.83l-1.321 4.352a.5.5 0 0 0 .623.622l4.353-1.32a2 2 0 0 0 .83-.497z"/><path d="m15 5 4 4"/>',
  trash: '<path d="M3 6h18"/><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"/><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"/><path d="M10 11v6"/><path d="M14 11v6"/>',
  dots: '<circle cx="12" cy="12" r="1"/><circle cx="19" cy="12" r="1"/><circle cx="5" cy="12" r="1"/>',
  globe: '<circle cx="12" cy="12" r="10"/><path d="M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20"/><path d="M2 12h20"/>',
  bulb: '<path d="M15 14c.2-1 .7-1.7 1.5-2.5 1-.9 1.5-2.2 1.5-3.5A6 6 0 0 0 6 8c0 1 .2 2.2 1.5 3.5.7.7 1.3 1.5 1.5 2.5"/><path d="M9 18h6"/><path d="M10 22h4"/>',
  cpu: '<rect width="16" height="16" x="4" y="4" rx="2"/><rect width="6" height="6" x="9" y="9" rx="1"/><path d="M15 2v2"/><path d="M15 20v2"/><path d="M2 15h2"/><path d="M2 9h2"/><path d="M20 15h2"/><path d="M20 9h2"/><path d="M9 2v2"/><path d="M9 20v2"/>',
  languages: '<path d="m5 8 6 6"/><path d="m4 14 6-6 2-3"/><path d="M2 5h12"/><path d="M7 2h1"/><path d="m22 22-5-10-5 10"/><path d="M14 18h6"/>',
  sliders: '<path d="M21 4h-7"/><path d="M10 4H3"/><path d="M21 12h-9"/><path d="M8 12H3"/><path d="M21 20h-5"/><path d="M12 20H3"/><path d="M14 2v4"/><path d="M8 10v4"/><path d="M16 18v4"/>',
  data: '<ellipse cx="12" cy="5" rx="9" ry="3"/><path d="M3 5V19A9 3 0 0 0 21 19V5"/><path d="M3 12A9 3 0 0 0 21 12"/>',
};
const NS = 'http://www.w3.org/2000/svg';

/** 生成一个图标。size 默认 1em（跟着字号走），颜色跟着文字颜色走 */
function icon(name, { size, cls } = {}) {
  const s = document.createElementNS(NS, 'svg');
  s.setAttribute('viewBox', '0 0 24 24');
  s.setAttribute('fill', 'none');
  s.setAttribute('stroke', 'currentColor');
  s.setAttribute('stroke-width', '2');
  s.setAttribute('stroke-linecap', 'round');
  s.setAttribute('stroke-linejoin', 'round');
  s.setAttribute('aria-hidden', 'true');
  s.setAttribute('class', 'ico' + (cls ? ' ' + cls : ''));
  if (size) { s.style.width = s.style.height = typeof size === 'number' ? size + 'px' : size; }
  s.innerHTML = P[name] || '';
  return s;
}
// ---------- 弹窗的弹簧手感 ----------
// 1. 电脑上：弹窗从刚才点的位置长出来（设 transform-origin，CSS 用弹簧放大）
// 2. 手机上：弹窗是底部面板，按住顶部往下拉，手指走到哪面板跟到哪；拉得够远或甩得够快就关掉，不然弹回去
const sheetMode = matchMedia('(max-width: 760px)');
let lastTap = null;
addEventListener('pointerdown', (e) => { lastTap = { x: e.clientX, y: e.clientY, t: Date.now() }; }, true);
const rawShowModal = HTMLDialogElement.prototype.showModal;
HTMLDialogElement.prototype.showModal = function () {
  rawShowModal.call(this);
  this.style.transformOrigin = '';
  if (sheetMode.matches || !lastTap || Date.now() - lastTap.t > 1500) return;
  const r = this.getBoundingClientRect();
  const x = Math.min(Math.max(lastTap.x - r.left, 0), r.width);
  const y = Math.min(Math.max(lastTap.y - r.top, 0), r.height);
  this.style.transformOrigin = `${Math.round(x)}px ${Math.round(y)}px`;
};

let grabbing = false;
document.addEventListener('touchstart', (e) => { if (grabbing) e.preventDefault(); }, { passive: false });
const isSheet = (d) => sheetMode.matches && d.open && !d.classList.contains('keep-center');
document.addEventListener('pointerdown', (e) => {
  const d = e.target.closest?.('dialog');
  if (!d || !isSheet(d) || e.button > 0) return;
  if (e.target.closest('button, input, textarea, select, a, label, [contenteditable]')) return;
  const r = d.getBoundingClientRect();
  // 只从顶部把手那一条开始拖；里面的内容已经往下滚过的话不拖（让它先滚）
  if (e.clientY - r.top > 56 || d.scrollTop > 0) return;
  grabbing = true; // 下面的 touchstart 据此不让浏览器把这一下当成滚动
  const y0 = e.clientY;
  let dy = 0;
  let moved = false;
  const trail = [{ y: y0, t: e.timeStamp }];
  const move = (ev) => {
    dy = ev.clientY - y0;
    if (!moved && Math.abs(dy) < 4) return;
    if (!moved) { moved = true; d.classList.add('dragging'); }
    // 往上拉有阻力，往下跟手
    const off = dy > 0 ? dy : -Math.sqrt(-dy) * 2;
    d.style.transform = `translateY(${off}px)`;
    trail.push({ y: ev.clientY, t: ev.timeStamp });
    if (trail.length > 5) trail.shift();
    ev.preventDefault();
  };
  const up = () => {
    grabbing = false;
    removeEventListener('pointermove', move);
    removeEventListener('pointerup', up);
    removeEventListener('pointercancel', up);
    if (!moved) return;
    const a = trail[0], b = trail[trail.length - 1];
    const v = (b.y - a.y) / Math.max(1, b.t - a.t); // 像素/毫秒，往下为正
    d.classList.remove('dragging');
    if (dy > r.height * 0.3 || (v > 0.5 && dy > 20)) {
      // 关掉：顺着手指的方向滑出去再关
      d.style.transition = 'transform .22s cubic-bezier(.4, 0, 1, 1)';
      d.style.transform = 'translateY(100%)';
      let done = false;
      const fin = () => { if (done) return; done = true; d.close(); d.style.transition = ''; d.style.transform = ''; };
      d.addEventListener('transitionend', fin, { once: true });
      setTimeout(fin, 300);
    } else {
      d.style.transform = ''; // 交给 CSS 的弹簧弹回去
    }
  };
  addEventListener('pointermove', move, { passive: false });
  addEventListener('pointerup', up);
  addEventListener('pointercancel', up);
});

// ---------- 弹窗 ----------
// dialogBox(标题, 内容…)：底部面板 / 居中弹窗，右下角一个“关闭”。返回 dialog；render(...) 换内容
function dialogBox(title, ...kids) {
  const body = h('div', { class: 'dlg-body' }, ...kids);
  const dlg = h('dialog', { class: 'wide' }, title ? h('h3', {}, title) : null, body,
    h('div', { class: 'dlg-actions' }, h('button', { type: 'button', class: 'ghost', onclick: () => dlg.close() }, T('关闭'))));
  dlg.render = (...k) => body.replaceChildren(...k.flat().filter(Boolean));
  closable(dlg);
  document.body.append(dlg);
  dlg.showModal();
  return dlg;
}
// 点弹窗外面关掉；关掉后从页面拿走
function closable(dlg) {
  dlg.addEventListener('click', (e) => {
    if (e.target !== dlg) return;
    const r = dlg.getBoundingClientRect();
    if (e.clientY < r.top || e.clientY > r.bottom || e.clientX < r.left || e.clientX > r.right) dlg.close();
  });
  dlg.addEventListener('close', () => {
    const t = document.getElementById('toast');
    if (dlg.contains(t)) document.body.append(t); // 提示条可能正放在弹窗里，别跟着一起没了
    dlg.remove();
  });
}

/*
Lucide 许可证（ISC）：
ISC License

Copyright (c) 2026 Lucide Icons and Contributors

Permission to use, copy, modify, and/or distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.

---

The following Lucide icons are derived from the Feather project:

airplay, alert-circle, alert-octagon, alert-triangle, aperture, arrow-down-circle, arrow-down-left, arrow-down-right, arrow-down, arrow-left-circle, arrow-left, arrow-right-circle, arrow-right, arrow-up-circle, arrow-up-left, arrow-up-right, arrow-up, at-sign, calendar, cast, check, chevron-down, chevron-left, chevron-right, chevron-up, chevrons-down, chevrons-left, chevrons-right, chevrons-up, circle, clipboard, clock, code, columns, command, compass, corner-down-left, corner-down-right, corner-left-down, corner-left-up, corner-right-down, corner-right-up, corner-up-left, corner-up-right, crosshair, database, divide-circle, divide-square, dollar-sign, download, external-link, feather, frown, hash, headphones, help-circle, info, italic, key, layout, life-buoy, link-2, link, loader, lock, log-in, log-out, maximize, meh, minimize, minimize-2, minus-circle, minus-square, minus, monitor, moon, more-horizontal, more-vertical, move, music, navigation-2, navigation, octagon, pause-circle, percent, plus-circle, plus-square, plus, power, radio, rss, search, server, share, shopping-bag, sidebar, smartphone, smile, square, table-2, tablet, target, terminal, trash-2, trash, triangle, tv, type, upload, x-circle, x-octagon, x-square, x, zoom-in, zoom-out

The MIT License (MIT) (for the icons listed above)

Copyright (c) 2013-present Cole Bemis

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
*/
