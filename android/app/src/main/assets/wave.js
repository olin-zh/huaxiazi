'use strict';
// 通话页的声波条：声音从中间冒出来，往两边散开、变小；没声音时缩成一排小点。
// 用法：wave.state(通话状态, 念回答时会不会报真实音量)，wave.level(0–1)，wave.stop()
const wave = (() => {
  const box = document.getElementById('orb'), cv = document.createElement('canvas'), g = cv.getContext('2d');
  box.append(cv);
  const BAR = 8, PITCH = 12, STEP = 16, SPREAD = 40; // 一根多宽、隔多远；每步多少毫秒；散到最边上要几步
  const hist = new Float32Array(SPREAD + 2);        // 最近的音量，hist[0] 最新
  const calm = matchMedia('(prefers-reduced-motion: reduce)');
  // 每根的高矮略有不同，看着才像声波；固定下来，免得乱抖
  const rough = (i) => { const x = Math.sin(i * 127.1 + 11.7) * 43758.5453; return 0.62 + 0.38 * (x - Math.floor(x)); };
  let st = 'off', real = true, since = 0, target = 0, heardAt = 0, now = 0, think = 0, base = 0, raf = 0, last = 0, acc = 0, frame = 0;

  function step(t) {
    let want = t - heardAt < 250 ? target : 0;
    // 系统声音不报音量：念的时候给一个像说话的起伏
    if (st === 'speak' && (!real || t - Math.max(heardAt, since) > 3000)) want = 0.42 + 0.22 * Math.sin(t / 130) * Math.sin(t / 370) + 0.12 * Math.sin(t / 83);
    if (st === 'off' || st === 'pause') want = 0;
    now += (want - now) * (want > now ? 0.38 : 0.13);
    think += ((st === 'think' ? 1 : 0) - think) * 0.08;
    base += ((st === 'listen' || st === 'speak' ? 1 : 0) - base) * 0.08;
    hist.copyWithin(1, 0); hist[0] = now;
  }
  function draw(t) {
    const w = box.clientWidth, hgt = box.clientHeight, r = devicePixelRatio || 1;
    if (!w || !hgt) return;
    if (cv.width !== Math.round(w * r) || cv.height !== Math.round(hgt * r)) { cv.width = Math.round(w * r); cv.height = Math.round(hgt * r); frame = 0; }
    if (frame++ % 15 === 0) g.fillStyle = getComputedStyle(box).color; // 换主题也跟着变
    g.setTransform(r, 0, 0, r, 0, 0); g.clearRect(0, 0, w, hgt); g.beginPath();
    const half = Math.floor((w / 2 - BAR) / PITCH), still = calm.matches;
    for (let i = -half; i <= half; i++) {
      const d = Math.abs(i) / half, at = still ? 0 : d * SPREAD, k = Math.floor(at);
      const v = hist[k] + (hist[k + 1] - hist[k]) * (at - k);
      const breath = base * (0.11 + (still ? 0 : 0.05 * Math.sin(t / 520 - d * 3)));
      const run = think * (still ? 0.18 : 0.06 + 0.28 * Math.pow(0.5 + 0.5 * Math.sin(t / 260 - i / 2.5), 2)); // 想的时候一道波从左走到右
      const tall = Math.max(BAR, hgt * Math.pow(0.5 + 0.5 * Math.cos(Math.PI * d), 0.85) * rough(i) * Math.min(1, v + breath + run));
      g.roundRect(w / 2 + i * PITCH - BAR / 2, (hgt - tall) / 2, BAR, tall, Math.min(BAR, tall) / 2);
    }
    g.fill();
  }
  function loop(t) {
    raf = requestAnimationFrame(loop);
    if (t - last < 14) return; // 高刷新率屏幕上也只画约 60 帧
    acc = Math.min(acc + t - last, 100); last = t;
    while (acc >= STEP) { step(performance.now()); acc -= STEP; }
    draw(t);
    if ((st === 'off' || st === 'pause') && now + think + base < 0.004 && Math.max(...hist) < 0.004) { cancelAnimationFrame(raf); raf = 0; } // 平了就不画了，省电
  }
  const go = () => { if (!raf) { last = performance.now(); raf = requestAnimationFrame(loop); } };
  addEventListener('resize', () => { if (!box.closest('[hidden]')) go(); });
  return {
    state(s, voiced = true) { real = voiced; if (s !== st) { st = s; since = performance.now(); target = 0; } go(); },
    level(v) { target = Math.max(0, Math.min(1, v)); heardAt = performance.now(); },
    stop() { st = 'off'; cancelAnimationFrame(raf); raf = 0; hist.fill(0); now = think = base = target = 0; },
  };
})();
