package local.chat.app;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;

/**
 * 语音输入：安卓 WebView 没有网页的语音识别，用系统的语音识别代替。
 * 开始后一直听：停顿了就把这一段交出去接着听，没出声也接着听，直到按停（网页那边按住说话松手时）。
 * 事件交给 emit：partial（还在说）、final（一段说完）、level（音量）、error（原因代号）、end。
 * 本机识别时由 Mic 录音再交给系统识别，识别服务自己不碰麦克风。
 * 都在主线程里调用（音量除外）。
 */
final class Voice {
    interface Emit { void send(String type, String text); }

    private final Context ctx;
    private final Emit emit;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private SpeechRecognizer sr;
    private boolean on;       // 用户还没按停
    private boolean gotText;  // 这一轮说出过东西
    private String lang;
    private long rmsAt;
    private int round;        // 第几轮识别
    private Mic mic;          // 本机识别时自己录音；用系统默认服务时为 null
    private String part = ""; // 这一轮最后的中间结果

    // 自带的识别：系统识别管边说边出字、判断说完没有；定稿的文字由它听同一段录音写出来，它听不出来才用系统的
    private final Hearing ear;
    private int waiting;      // 还有几段在听写
    private int session;      // 第几次听；放弃之后回来的结果不要
    private boolean ended;    // 已经不听了，等听写完再报“结束”
    private boolean sent;     // 这一轮已经交去听写，系统识别后来的结果不要了
    private boolean released; // 用户松手了（按住说话），不是出错停的

    Voice(Context ctx, Hearing ear, Emit emit) { this.ctx = ctx; this.ear = ear; this.emit = emit; }

    boolean active() { return sr != null || ended; }

    /** 请系统下载本机识别的语言包（安卓 13 起）：系统自己弹确认和下载进度。返回空字符串表示已交给系统 */
    String download(String lang) {
        if (android.os.Build.VERSION.SDK_INT < 33) return "安卓版本太旧";
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) return "这台平板没有本机语音识别";
        SpeechRecognizer r = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx);
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        try { r.triggerModelDownload(i); }
        catch (Exception e) { r.destroy(); return "系统不支持：" + e.getMessage(); }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(r::destroy, 60000);
        return "";
    }

    void start(String lang) {
        if (sr != null || ended) return;
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            emit.send("error", "unavailable");
            emit.send("end", "");
            return;
        }
        this.lang = lang;
        on = true;
        gotText = released = false;
        ear.warm();
        // 优先只在本机识别（语音不出平板）；本机识别用不了时才用系统默认的识别服务
        offline = !forceOnline && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx);
        sr = offline ? SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) : SpeechRecognizer.createSpeechRecognizer(ctx);
        sr.setRecognitionListener(listener);
        emit.send("mode", offline ? "offline" : "online");
        if (offline) {
            mic = new Mic(db -> level((db + 50) * 0.4f - 2)); // 换算成系统识别的音量范围：-2 到 10
            if (!mic.start()) { mic = null; emit.send("error", "audio-capture"); finish(); return; }
        }
        listen();
    }

    private boolean offline;      // 这一轮用的是本机识别
    private boolean forceOnline;  // 本机识别缺语言包等：这次改用系统默认服务

    /** 用户按停：把最后一段识别完再结束 */
    void stop() {
        on = false;
        if (sr == null) return;
        released = true;
        if (mic == null) { sr.stopListening(); return; }
        mic.stop(); // 录到的送完后识别服务自己收尾；万一没动静，过一会儿催它
        SpeechRecognizer s = sr;
        ui.postDelayed(() -> { if (sr == s) s.stopListening(); }, 1200);
        ui.postDelayed(() -> { if (sr == s) { flush(); finish(); } }, 4000);
    }

    /** 切到后台等：直接放弃 */
    void cancel() {
        session++; waiting = 0;
        if (sr == null) { if (ended) { ended = false; emit.send("end", ""); } return; }
        on = released = false;
        sr.cancel();
        finish();
    }

    private void listen() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        if (lang != null && !lang.isEmpty()) i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.getPackageName());
        i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        if (part.isEmpty() && mic != null) mic.trim(3);
        part = ""; sent = false;
        round++;
        if (mic != null) {
            try { i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, mic.next()); }
            catch (java.io.IOException e) { emit.send("error", "audio-capture"); finish(); return; }
            i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1);
            i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT);
            i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, Mic.RATE);
        }
        sr.startListening(i);
    }

    private void finish() {
        if (sr == null) return;
        if (mic != null) {
            // 松手了系统识别却一个字都没有（比如选着中文说日语）：只要有声音就让自带的识别听听看
            if (released && !gotText && ear.usable()) { byte[] b = mic.take(); if (loud(b)) deliver("", b); }
            mic.close(); mic = null;
        }
        sr.destroy();
        sr = null;
        on = false;
        if (waiting > 0) ended = true; else emit.send("end", "");
    }

    /** 有时只有中间结果、最终结果是空的：用最后的中间结果，不丢掉说过的话 */
    private void flush() {
        if (part.isEmpty()) return;
        String sys = part;
        gotText = true; part = "";
        deliver(sys, mic == null ? null : mic.take());
    }

    /** 定稿一段：有录音就让自带的识别再听一遍，它没结果时用系统识别的 */
    private void deliver(String sys, byte[] pcm) {
        if (waiting == 0 && (pcm == null || !ear.usable())) { if (!sys.isEmpty()) emit.send("final", sys); return; }
        final int my = session;
        waiting++;
        ear.hear(pcm == null ? new byte[0] : pcm, t -> {
            if (my != session) return;
            waiting--;
            String s = t.isEmpty() ? sys : t;
            if (!s.isEmpty()) emit.send("final", s);
            if (waiting == 0 && ended) { ended = false; emit.send("end", ""); }
        });
    }

    /** 有没有像说话那么响的声音：最响的半秒比 -45 分贝大 */
    private static boolean loud(byte[] b) {
        int w = Mic.RATE; // 半秒的字节数
        double top = 0;
        for (int at = 0; at + w <= b.length; at += w / 2) {
            double s = 0;
            for (int i = at; i < at + w; i += 2) { int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8)); s += (double) v * v; }
            top = Math.max(top, s / (w / 2));
        }
        return 10 * Math.log10(top / (32768.0 * 32768.0) + 1e-10) > -45;
    }

    private void level(float v) {
        // 音量给通话页的声波条用，一秒最多十来次
        long now = android.os.SystemClock.uptimeMillis();
        if (now - rmsAt < 80) return;
        rmsAt = now;
        emit.send("level", String.valueOf(Math.round(v * 10) / 10f));
    }

    private static String first(Bundle b) {
        ArrayList<String> r = b == null ? null : b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return r == null || r.isEmpty() ? "" : r.get(0);
    }

    private final RecognitionListener listener = new RecognitionListener() {
        @Override public void onPartialResults(Bundle b) {
            String t = first(b);
            if (!t.isEmpty() && !sent) { part = t; emit.send("partial", t); }
        }

        @Override public void onResults(Bundle b) {
            String t = first(b);
            if (!t.isEmpty() && !sent) part = t;
            flush();
            if (on && sr != null) listen(); // 只是停顿了一下：接着听
            else finish();
        }

        @Override public void onError(int code) {
            flush();
            boolean silence = code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT;
            // 还按着（没按停）只是一阵没出声：接着听。按住说话时想一下再开口很常见，系统几秒没声音就会报这个
            if (silence && on && sr != null) { sr.cancel(); listen(); return; }
            // 本机识别不支持中文或语言包没下载：换系统默认识别服务重来一次
            if (offline && !gotText && (code == 12 || code == 13 || code == SpeechRecognizer.ERROR_CLIENT || code == SpeechRecognizer.ERROR_SERVER_DISCONNECTED)) {
                if (mic != null) { mic.close(); mic = null; }
                sr.destroy(); sr = null; forceOnline = true; boolean keep = on;
                start(lang); forceOnline = false; if (!keep) stop();
                return;
            }
            // 按停时最后一段是空的：说过话就算正常结束，不算出错
            if (!(silence && gotText)) emit.send("error", reason(code));
            finish();
        }

        @Override public void onReadyForSpeech(Bundle b) { if (mic != null) mic.opened(); }
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float v) {
            if (mic == null) level(v);
        }
        @Override public void onBufferReceived(byte[] b) {}
        @Override public void onEndOfSpeech() {
            if (mic == null) return;
            // 听出一段说完了：它要等声音送完才给最终结果，所以这一轮到此为止，后面的声音留给下一轮
            mic.cut();
            if (!part.isEmpty() && ear.usable()) { flush(); sent = true; } // 定稿不靠系统识别，不用等它的最终结果
            int n = round;
            ui.postDelayed(() -> { if (sr != null && mic != null && on && n == round) { flush(); sr.cancel(); listen(); } }, 800);
        }
        @Override public void onEvent(int t, Bundle b) {}
    };

    /** 换成网页语音识别的错误代号，网页那边已经有对应的中文说明 */
    private static String reason(int code) {
        switch (code) {
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: return "not-allowed";
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: return "no-speech";
            case SpeechRecognizer.ERROR_AUDIO: return "audio-capture";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
            case SpeechRecognizer.ERROR_SERVER: return "network";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: return "busy";
            case 12: case 13: return "language"; // 不支持这种语言 / 语言包没下载
            default: return "error-" + code;
        }
    }
}
