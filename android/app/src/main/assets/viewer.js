'use strict';
// 看大图，从我另一个 App 搬来
/**
 * 点缩略图看大图：双指或触控板捏合缩放，放大后拖着看，双击放大/还原；点一下或按 Esc 关掉。
 * 同一段对话（或输入框上方待发的图）里的图排成一串：左右划、方向键、触控板两指横扫切换上一张/下一张
 */
function showImage(src, { from = null } = {}) {
  const scope = from?.closest('.chat-list, .img-tray');
  const els = scope ? [...scope.querySelectorAll('.msg-imgs img, .thumb img')] : [];
  let list = els.map((el) => ({ src: el.getAttribute('src') }));
  let idx = els.indexOf(from);
  if (idx < 0) { list = [{ src }]; idx = 0; }
  // 两张图轮着用：一张是现在看的，另一张划动时从旁边跟进来
  const mk = (it) => h('img', { src: it?.src, alt: '', draggable: 'false' });
  let img = mk(list[idx]);
  let slide = h('div', { class: 'lb-slide' }, img);
  let peekImg = mk(null);
  let peek = h('div', { class: 'lb-slide' }, peekImg);
  const count = list.length > 1 ? h('div', { class: 'lb-count' }) : null;
  const box = h('div', { class: 'lightbox' }, slide, peek, count);
  const chrome = () => {
    if (count) count.textContent = `${idx + 1} / ${list.length}`;
  };
  chrome();
  const close = () => { clearTimeout(tapTimer); clearTimeout(flip?.timer); box.remove(); document.removeEventListener('keydown', onKey, true); };
  const onKey = (e) => {
    if (e.key === 'Escape') { e.stopPropagation(); close(); }
    else if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') { e.stopPropagation(); e.preventDefault(); step(e.key === 'ArrowRight' ? 1 : -1); }
  };
  document.addEventListener('keydown', onKey, true);
  box.closeIt = close; // 返回手势先关它（app.js 的 appBack）
  document.body.append(box);

  // 缩放：图片左上角为原点，屏幕坐标 = 原位置 + 平移 + 倍数 × 图内坐标
  const MAX = 8;
  let s = 1, tx = 0, ty = 0;
  const base = () => ({ x: img.offsetLeft, y: img.offsetTop, w: img.offsetWidth, h: img.offsetHeight });
  const paint = (anim) => {
    img.style.transition = anim ? 'transform .2s ease-out' : 'none';
    img.style.transform = `translate(${tx}px, ${ty}px) scale(${s})`;
    box.classList.toggle('zoomed', s > 1.01);
  };
  // 以屏幕上 (fx, fy) 这点为中心，缩放到 ns 倍
  const zoomAt = (ns, fx, fy) => {
    const b = base();
    const lx = (fx - b.x - tx) / s, ly = (fy - b.y - ty) / s;
    s = ns; tx = fx - b.x - s * lx; ty = fy - b.y - s * ly;
  };
  // 松手后收拾：小于原大就弹回；图比屏幕小的方向居中，比屏幕大的方向不让露出空边
  const settle = () => {
    if (s <= 1.01) { s = 1; tx = 0; ty = 0; return paint(true); }
    const b = base(), W = box.clientWidth, H = box.clientHeight;
    const fit = (t, o, len, view) => {
      const size = len * s;
      if (size <= view) return (view - size) / 2 - o;
      return Math.min(-o, Math.max(view - size - o, t));
    };
    tx = fit(tx, b.x, b.w, W); ty = fit(ty, b.y, b.h, H);
    paint(true);
  };

  // 翻页：一张图的宽度再空 16px 是相邻两张的间距
  const GAP = 16;
  const span = () => box.clientWidth + GAP;
  const place = (el, x, anim) => {
    el.style.transition = anim ? 'transform .32s var(--ease-out)' : 'none';
    el.style.transform = x ? `translateX(${x}px)` : '';
  };
  place(peek, span());
  let flip = null; // 正在翻的那一下：新的一下开始前先让它直接到位
  const finishFlip = () => { if (flip) { clearTimeout(flip.timer); flip.done(); } };
  // 往 d（1 下一张，-1 上一张）翻；dx 是手指已经拖出的距离，从那里接着动
  const step = (d, dx = 0) => {
    finishFlip();
    const n = list[idx + d];
    if (!n) { place(slide, 0, true); place(peek, d * span(), true); return false; }
    if (s > 1.01) { s = 1; tx = 0; ty = 0; paint(false); }
    if (peekImg.getAttribute('src') !== n.src) peekImg.src = n.src;
    peekImg.style.transition = 'none'; peekImg.style.transform = '';
    place(slide, dx); place(peek, dx + d * span());
    peek.offsetWidth; // 先落位，再动画
    place(slide, -d * span(), true); place(peek, 0, true);
    [slide, peek] = [peek, slide];
    [img, peekImg] = [peekImg, img];
    idx += d;
    chrome();
    flip = { timer: setTimeout(() => flip?.done(), 340), done: () => { flip = null; place(peek, span()); } };
    return true;
  };
  // 原大时左右拖：现在这张跟着手走，旁边那张跟进来；到头了就只拖得动一点
  let swipe = null; // { trail: [{x, t}] }
  const swipePaint = (dx) => {
    const d = dx < 0 ? 1 : -1, n = list[idx + d];
    if (!n) { place(slide, dx * 0.3); place(peek, span()); return; }
    if (peekImg.getAttribute('src') !== n.src) peekImg.src = n.src;
    place(slide, dx); place(peek, dx + d * span());
  };
  const swipeEnd = (dx) => {
    const tr = swipe.trail, a = tr[0], c = tr[tr.length - 1];
    const v = a && c ? (c.x - a.x) / Math.max(1, c.t - a.t) : 0; // 像素/毫秒
    swipe = null;
    const d = dx < 0 ? 1 : -1;
    const far = Math.abs(dx) > box.clientWidth * 0.22;
    const fling = Math.abs(v) > 0.4 && Math.sign(v) === Math.sign(dx) && Math.abs(dx) > 20;
    if ((far || fling) && step(d, dx)) return;
    place(slide, 0, true); place(peek, d * span(), true);
  };

  // 原大时一根手指往下拖：图跟着手走、越往下越小、背景越淡；松手往下够远或甩得快就关掉，不然弹回去
  let pull = null; // { trail: [{y, t}] }
  const pullPaint = (dx, dy) => {
    const b = base();
    const k = 1 - Math.min(0.3, Math.max(0, dy) / 1200);
    img.style.transition = 'none';
    img.style.transform = `translate(${dx + (1 - k) * b.w / 2}px, ${dy + (1 - k) * b.h / 2}px) scale(${k})`;
    box.style.transition = 'none';
    box.style.backgroundColor = `rgba(0,0,0,${(0.88 * (1 - Math.min(1, Math.abs(dy) / 500))).toFixed(3)})`;
  };
  const pullEnd = (dx, dy) => {
    const tr = pull.trail, a = tr[0], c = tr[tr.length - 1];
    const v = a && c ? (c.y - a.y) / Math.max(1, c.t - a.t) : 0; // 像素/毫秒，往下为正
    pull = null;
    if (dy > 140 || (v > 0.6 && dy > 30)) {
      // 顺着往下滑出去再关
      img.style.transition = 'transform .22s cubic-bezier(.4, 0, 1, 1)';
      img.style.transform = `translate(${dx}px, ${dy + box.clientHeight}px) scale(.7)`;
      box.style.transition = 'background-color .22s ease-in';
      box.style.backgroundColor = 'rgba(0,0,0,0)';
      setTimeout(close, 220);
      return;
    }
    img.style.transition = 'transform .5s var(--spring-pop)';
    img.style.transform = 'translate(0px, 0px) scale(1)';
    box.style.transition = 'background-color .3s ease-out';
    box.style.backgroundColor = '';
  };

  const pts = new Map();
  let pinch = null, moved = false, multi = false, lastTap = null, tapTimer = 0, sx = 0, sy = 0;
  const two = () => { const [a, c] = [...pts.values()]; return { d: Math.hypot(a.x - c.x, a.y - c.y) || 1, x: (a.x + c.x) / 2, y: (a.y + c.y) / 2 }; };
  box.addEventListener('pointerdown', (e) => {
    try { box.setPointerCapture(e.pointerId); } catch {}
    pts.set(e.pointerId, { x: e.clientX, y: e.clientY });
    if (pts.size === 1) { finishFlip(); moved = false; multi = false; sx = e.clientX; sy = e.clientY; }
    if (pts.size === 2) {
      multi = true;
      if (pull) { pull = null; img.style.transform = ''; box.style.backgroundColor = ''; } // 拖着拖着放下第二根手指：改成缩放
      if (swipe) { swipe = null; place(slide, 0, true); place(peek, span()); }
      const m = two(); pinch = { d: m.d, x: m.x, y: m.y, s, tx, ty };
    }
  });
  box.addEventListener('pointermove', (e) => {
    const p = pts.get(e.pointerId);
    if (!p) return;
    const dx = e.clientX - p.x, dy = e.clientY - p.y;
    p.x = e.clientX; p.y = e.clientY;
    if (Math.hypot(e.clientX - sx, e.clientY - sy) > 8) moved = true;
    if (pts.size >= 2 && pinch) {
      const m = two();
      const b = base(); // 两指刚落下时捏住的那一点，跟着两指中点走
      const lx = (pinch.x - b.x - pinch.tx) / pinch.s, ly = (pinch.y - b.y - pinch.ty) / pinch.s;
      s = Math.min(MAX, Math.max(0.6, pinch.s * m.d / pinch.d));
      tx = m.x - b.x - s * lx; ty = m.y - b.y - s * ly;
      paint(false);
    } else if (pts.size === 1 && s > 1.01 && moved) {
      tx += dx; ty += dy;
      paint(false);
    } else if (pts.size === 1 && !multi && moved) {
      // 刚开始拖时看方向：横着拖是翻页（有不止一张时），不然是往下拖关掉
      if (!swipe && !pull) {
        if (list.length > 1 && Math.abs(e.clientX - sx) > Math.abs(e.clientY - sy)) swipe = { trail: [] };
        else pull = { trail: [] };
      }
      if (swipe) {
        swipe.trail.push({ x: e.clientX, t: e.timeStamp });
        if (swipe.trail.length > 5) swipe.trail.shift();
        return swipePaint(e.clientX - sx);
      }
      pull.trail.push({ y: e.clientY, t: e.timeStamp });
      if (pull.trail.length > 5) pull.trail.shift();
      pullPaint(e.clientX - sx, e.clientY - sy);
    }
  });
  const up = (e) => {
    if (!pts.delete(e.pointerId)) return;
    if (pts.size === 1) { // 两指剩一指：接着拖，不跳
      pinch = null;
      return;
    }
    if (pts.size) return;
    pinch = null;
    if (swipe) return swipeEnd(e.type === 'pointercancel' ? 0 : e.clientX - sx);
    if (pull) return e.type === 'pointercancel' ? pullEnd(0, 0) : pullEnd(e.clientX - sx, e.clientY - sy);
    if (multi || moved || e.type === 'pointercancel') return settle();
    // 点了一下：短时间内再点一下算双击（放大 / 还原），否则关掉
    const now = Date.now();
    if (lastTap && now - lastTap.t < 300 && Math.hypot(e.clientX - lastTap.x, e.clientY - lastTap.y) < 40) {
      clearTimeout(tapTimer); lastTap = null;
      if (s > 1.01) { s = 1; tx = 0; ty = 0; paint(true); }
      else { zoomAt(2.5, e.clientX, e.clientY); settle(); }
      return;
    }
    lastTap = { t: now, x: e.clientX, y: e.clientY };
    clearTimeout(tapTimer);
    tapTimer = setTimeout(() => { lastTap = null; if (s <= 1.01) close(); }, 300);
  };
  box.addEventListener('pointerup', up);
  box.addEventListener('pointercancel', up);
  // Mac 触控板捏合是带 ctrl 的滚轮；放大后两指滑动就是平移；原大时两指横扫翻页（一次扫只翻一张）
  let wheelEnd = 0, wx = 0, wlock = false, wquiet = 0;
  box.addEventListener('wheel', (e) => {
    e.preventDefault();
    if (!e.ctrlKey && s <= 1.01 && list.length > 1 && Math.abs(e.deltaX) > Math.abs(e.deltaY)) {
      clearTimeout(wquiet); wquiet = setTimeout(() => { wx = 0; wlock = false; }, 200);
      if (!wlock) { wx += e.deltaX; if (Math.abs(wx) > 60) { wlock = true; step(wx > 0 ? 1 : -1); } }
      return;
    }
    if (e.ctrlKey) zoomAt(Math.min(MAX, Math.max(1, s * Math.exp(-e.deltaY * 0.01))), e.clientX, e.clientY);
    else if (s > 1.01) { tx -= e.deltaX; ty -= e.deltaY; }
    else return;
    paint(false);
    clearTimeout(wheelEnd); wheelEnd = setTimeout(settle, 150);
  }, { passive: false });
}
