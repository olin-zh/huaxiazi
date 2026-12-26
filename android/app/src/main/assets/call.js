'use strict';
// 语音通话：听 → 想 → 边生成边念 → 接着听，不用按键。中文、日语可切换。
// 念的时候不听（半双工），免得平板听到自己的声音；想打断就点一下声波。
// 内容照常存进当前对话，挂断后能在对话页看到。

// 通话页的状态文字跟界面语言走
const CALL_ST = { off: '正在连接…', listen: '在听，直接说话就行', hear: '在听…', think: '在想…', speak: '在说…点一下声波打断', pause: '已静音，点声波继续' };
// tail：前面聊过别的语言时，光靠 sys 模型常跟着用回那种语言（实测日语只有 4/13 次答对语言，加上后 12/12）
const LANGS = {
  zh: {
    name: '中文', rec: 'cmn-Hans-CN', tail: '（请只用中文回答）',
    sys: '你正在和用户用语音通话，你的回答会被念出来。用自然的中文口语回答，像聊天一样简短，一般一到两句话，每句别太长；用户要求详细时再多说。不要用 Markdown、列表、表格、代码、括号注释、表情符号，不要夹英文单词。用户的话来自语音识别，可能有错字，按最合理的意思理解。',
    tone: '说话像一位温柔的邻家姐姐：平静、亲切、带一点笑意，先接住对方的心情，再说事情。用“呀、呢、哦、啦”这类语气词要自然，不要句句都加。不说教、不客套、不讲大道理，不用“作为AI”“希望对你有帮助”“随时找我”这类话。报数据时只挑一两个最要紧的，像聊天那样说出来。不要每次都用反问收尾，大多数时候说完就停。',
    look: '嗯，我帮你看看哦。',
  },
  ja: {
    name: '日本語', rec: 'ja-JP', tail: '（必ず日本語だけで答えてください）',
    sys: 'あなたはユーザーと音声で通話しています。回答は読み上げられます。自然な話し言葉の日本語で、会話のように短く、ふつうは一〜二文、一文は短めに答えてください。詳しくと頼まれたときだけ長く話します。Markdown、箇条書き、表、コード、かっこ書き、絵文字は使わず、中国語や英語の単語を混ぜないでください。ユーザーの発言は音声認識の結果なので誤字があり得ます。文脈から自然に解釈してください。',
    tone: '話し方は、近所のやさしいお姉さんのように。落ち着いて、親しみがあって、少しほほえんでいる感じで、まず相手の気持ちを受けとめてから話します。「です・ます」より、やわらかいタメ口まじりで、「ね」「よ」は自然な範囲で。お説教、決まり文句、「AIとして」「お役に立てれば」のような言い方はしません。数字は大事なものを一つか二つだけ、会話の中でさらっと伝えます。毎回質問で終わらせず、たいていは言い終えたらそのまま止まります。',
    look: 'うん、ちょっと見てみるね。',
  },
};
const lang = () => LANGS[cfg.voiceLang] || LANGS.zh;
// 选了角色就按角色的性格说话，没选才用姐姐口吻
const callSys = (c) => lang().sys + (roleOf(c) ? '' : '\n' + lang().tone);

// 停顿多久算说完：识别自己会等一小会儿，这里再多等一点，免得想一下就被抢话
const GRACE = 650;

let call = null; // { state, heard, grace, seq, parts, buf, busyTries, muted, rows }

// ---------- 切句子、清理要念的文字 ----------
function speakable(s) {
  return s.replace(/```[\s\S]*?(```|$)/g, ' ').replace(/https?:\/\/\S+/g, ' ')
    .replace(/[#*`>|_~]/g, '').replace(/^\s*[-•]\s+/gm, '')
    .replace(/[\p{Extended_Pictographic}\u200d\ufe0f]/gu, '').trim();
}
// 从 buf 里取出能念的整句；first = 这次回答的第一句，遇到逗号就先念，少等一会儿
function takeSentences(buf, first, end) {
  const out = []; let from = 0;
  for (let i = 0; i < buf.length; i++) {
    const c = buf[i];
    const stop = '。！？!?；\n'.includes(c) || (first && !out.length && '，、,'.includes(c) && i - from >= 9);
    if (!stop) continue;
    // 连着的标点和后引号跟着前一句
    while (i + 1 < buf.length && '。！？!?”」』）)'.includes(buf[i + 1])) i++;
    if (i + 1 >= buf.length && !end && c !== '\n') break; // 可能还有后引号没到
    out.push(buf.slice(from, i + 1)); from = i + 1;
  }
  let rest = buf.slice(from);
  if (end && rest.trim()) { out.push(rest); rest = ''; }
  return { out, rest };
}
// 这一句用哪种声音念：有假名一定是日语；日语通话里一长串没有假名的汉字当中文
function langFor(s) {
  if (/[\u3040-\u30ff]/.test(s)) return 'ja';
  if (cfg.voiceLang === 'ja') return (s.match(/[\u4e00-\u9fff]/g) || []).length > 8 ? 'zh' : 'ja';
  return 'zh';
}

// ---------- 状态 ----------
function setCall(st) {
  if (!call) return;
  call.state = st;
  $('call').dataset.st = st;
  const t = T(CALL_ST[st === 'listen' && call.live ? 'hear' : st] || '');
  $('callState').textContent = t; $('orb').setAttribute('aria-label', t);
  const v = engine.voice || {}; wave.state(st, !!(v.on && v.have && !v.error));
  $('btnMute').replaceChildren(icon(call.muted ? 'micOff' : 'mic'));
  $('btnMute').classList.toggle('on', call.muted);
  $('btnMute').setAttribute('aria-label', call.muted ? T('取消静音') : T('静音'));
  for (const b of $('callLang').querySelectorAll('button')) { const on = b.dataset.lang === cfg.voiceLang; b.classList.toggle('on', on); b.setAttribute('aria-pressed', String(on)); }
  placePill($('callLang'));
}
// 字幕：一轮一对气泡。live = 还没说完，cut = 被打断
function line(who, text, live) {
  const key = who + call.turn;
  let r = call.rows.get(key);
  if (!r) {
    if (!text) return;
    r = h('div', { class: `call-line ${who}` }); call.rows.set(key, r); $('callLines').append(r);
  }
  r.textContent = text; r.classList.toggle('live', !!live);
  $('callLines').scrollTop = $('callLines').scrollHeight;
}
function markCut() { const r = call.rows.get('bot' + call.turn); if (r && (call.state === 'speak' || call.state === 'think')) { r.classList.remove('live'); r.classList.add('cut'); } }

async function openCall() {
  if (call) return;
  if (gen) { toast(T('上一个回答还在生成，先停掉它'), true); return; }
  if (rec) dropHold();
  const me = call = { state: 'off', heard: '', grace: 0, seq: 0, parts: new Set(), buf: '', busyTries: 0, noVoice: false, muted: false, turn: 0, rows: new Map() };
  input.blur();
  $('call').hidden = false; $('callLines').textContent = ''; $('callName').textContent = (roleOf(cur) || {}).name || '话匣子';
  delete $('callLang').querySelector('.seg-pill').dataset.placed;
  if (N.keepOn) N.keepOn(true);
  setCall('off');
  if (V.warm) V.warm(cfg.voiceLang); // 趁还没开口先把声音载好
  try { await waitReady(); } catch (e) { if (call === me) { closeCall(); engineSheet(); } return; }
  if (call === me && call.state === 'off') listen();
}
function closeCall() {
  if (!call) return;
  const wasGen = gen && gen.call;
  halt(); call = null;
  if (wasGen) stopGen();
  $('call').hidden = true; wave.stop();
  if (N.keepOn) N.keepOn(false);
  renderChat(true); renderChatList(); updateSend(); nextQueued();
}
// 停掉正在听和正在念的
function halt() {
  clearTimeout(call.grace); call.grace = 0;
  call.parts.clear(); call.buf = ''; call.done = true;
  V.cancel(); V.hush();
}
function pauseCall() { if (!call || call.state === 'pause') return; const g = gen && gen.call; markCut(); halt(); call.seq++; call.heard = ''; call.muted = true; setCall('pause'); if (g) stopGen(); }

function listen() {
  if (!call) return;
  call.heard = ''; call.live = call.settling = false; clearTimeout(call.grace); call.grace = 0;
  if (call.muted) { setCall('pause'); return; }
  setCall('listen');
  V.start(lang().rec);
}

// 语音识别的事件（通话中 app.js 的 onVoice 会转到这里）
function callVoice(type, text) {
  if (call.state !== 'listen') return;
  if (type === 'level') { if (+text > 0) call.loudAt = Date.now(); wave.level((+text + 2) / 12); }
  else if (type === 'partial') {
    if (!call.live) { call.live = true; call.turn++; $('callState').textContent = T(CALL_ST.hear); }
    call.said = call.heard + text; line('me', call.said, true);
    // 兜底：有时识别只给中间结果、不给最终结果，太久没动静就用手上的字
    clearTimeout(call.grace); call.quiet = 0; call.grace = setTimeout(settle, 2500);
  } else if (type === 'final') {
    call.busyTries = 0;
    call.heard += (call.heard && cfg.voiceLang === 'zh' && !/[，。！？,.!?]$/.test(call.heard) ? '，' : '') + text.trim();
    if (!call.live) { call.live = true; call.turn++; }
    call.said = call.heard; line('me', call.said, true);
    clearTimeout(call.grace); call.grace = setTimeout(callSend, GRACE);
  } else if (type === 'error') {
    if (text === 'language') { const l = cfg.voiceLang; closeCall(); langSheet(l); return; }
    if (text === 'no-speech') return; // 后面的 end 会接着听
    if ((text === 'busy' || text.startsWith('error-')) && call.busyTries++ < 3) return;
    toast(voiceErr[text] ? T(voiceErr[text]) : T('语音识别出错：{0}', text), true); pauseCall();
  } else if (type === 'end' && call.settling) { call.heard = call.heard || call.said || ''; callSend(); }
  else if (type === 'end') setTimeout(() => { if (call && call.state === 'listen' && !call.grace) V.start(lang().rec); }, 400);
}

// 不再等了，把已经听到的定稿。中间结果停了但还有人在说（比如说的不是选的那种语言）就再等等，最多多等 8 秒
function settle() {
  if (!call || call.state !== 'listen') return;
  if (Date.now() - (call.loudAt || 0) < 700 && ++call.quiet < 16) { call.grace = setTimeout(settle, 500); return; }
  finishTalk();
}
function finishTalk() {
  clearTimeout(call.grace); call.settling = true; V.stop();
  call.grace = setTimeout(() => { if (call && call.state === 'listen') { call.heard = call.said || call.heard; callSend(); } }, 1800);
}
async function callSend() {
  if (!call) return;
  const text = call.heard.trim();
  clearTimeout(call.grace); call.grace = 0; call.live = call.settling = false;
  if (!text) return;
  V.cancel();
  const seq = ++call.seq;
  call.buf = ''; call.parts.clear(); call.done = false; call.first = true;
  setCall('think'); line('me', text, false);
  // 刚打断的那次还没收尾：等它收完
  for (let i = 0; gen && i < 40; i++) await new Promise((r) => setTimeout(r, 50));
  if (!call || call.seq !== seq || call.state !== 'think') return;
  const c = ensureChat(text);
  c.messages.push({ role: 'user', text, time: Date.now() });
  await save(c);
  if (!call || call.seq !== seq || call.state !== 'think') return;
  const mine = () => call && call.seq === seq && (call.state === 'think' || call.state === 'speak');
  const m = await generate(c, {
    call: true, system: callSys(c), tail: lang().tail,
    // 要去查资料：先说一声，免得干等
    onTool: (said) => {
      if (!mine()) return;
      feed(true);
      if (call.first && !said.trim()) { const id = ++partId; call.parts.add(id); V.part(lang().look, cfg.voiceLang, id); }
      setCall('think'); $('callState').textContent = T('正在查资料…');
    },
    onText: (d, all) => { if (!mine()) return; line('bot', all.replace(/[*#`]/g, ''), true); call.buf += d; feed(false); },
  });
  if (!mine()) return;
  if (m.error) { toast(Tn(m.error), true); pauseCall(); return; }
  if (m.text) line('bot', m.text.replace(/[*#`]/g, ''), false);
  feed(true); call.done = true; maybeListen();
}
let partId = 0;
function feed(end) {
  const { out, rest } = takeSentences(call.buf, call.first, end);
  call.buf = rest;
  for (const s of out) {
    const t = speakable(s);
    if (!/[\p{L}\p{N}]/u.test(t)) continue;
    call.first = false;
    const id = ++partId; call.parts.add(id);
    if (call.state === 'think') setCall('speak');
    V.part(t, langFor(t), id);
  }
}
// 正在念的声音有多响（只有话匣子自己的声音会报）
window.onSpeakLevel = (v) => { if (call && call.state === 'speak') wave.level(v); };
window.onPart = (id) => { if (call && call.parts.delete(id)) maybeListen(); };
function maybeListen() {
  if (!call || !call.done || call.parts.size || (call.state !== 'speak' && call.state !== 'think')) return;
  const seq = call.seq;
  // 等喇叭里的尾音过去再听
  setTimeout(() => { if (call && call.seq === seq && (call.state === 'speak' || call.state === 'think')) listen(); }, 300);
}
window.onNoVoice = (l) => {
  if (call) { if (call.noVoice) return; call.noVoice = true; }
  voiceSheet(l);
};
window.onAppPause = () => pauseCall();

// 点声波：听的时候 = 我说完了；想和念的时候 = 打断；静音时 = 继续
function tapOrb() {
  if (!call || call.state === 'off') return;
  if (call.state === 'listen') { if (call.live && call.said && !call.settling) finishTalk(); return; }
  if (call.state === 'pause') call.muted = false;
  const g = gen && gen.call;
  markCut(); halt(); call.seq++; if (g) stopGen();
  listen();
}
// 静音：正在听就停下；它在想、在念就让它说完，说完不再听
function toggleMute() {
  if (!call || call.state === 'off') return;
  call.muted = !call.muted;
  if (call.state === 'pause' && !call.muted) listen();
  else if (call.state === 'listen' && call.muted) { clearTimeout(call.grace); call.grace = 0; call.heard = ''; setCall('pause'); V.cancel(); }
  else setCall(call.state);
}
function setLang(l) {
  if (l === cfg.voiceLang) return;
  cfg.voiceLang = l; saveCfg(); updateSend();
  call.noVoice = false;
  if (call.state === 'listen') { V.cancel(); listen(); } else setCall(call.state);
}

$('orb').onclick = tapOrb;
$('btnHang').onclick = closeCall;
$('btnMute').onclick = toggleMute;
$('callLang').onclick = (e) => { const b = e.target.closest('button'); if (b && call) setLang(b.dataset.lang); };
