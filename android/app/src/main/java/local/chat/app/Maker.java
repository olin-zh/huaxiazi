package local.chat.app;

import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.io.OutputStream;
import java.text.Normalizer;
import java.util.ArrayList;

/**
 * 做一个新声音。来源两种：现场录音，或从选中的音频、视频里截一段。
 * 修整 → 用本机识别听写出录音里说的话（引擎要靠它对齐，用户可以改） → 交给语音进程做成音色。
 * 声音只在内存里，不另存文件，全程不联网。都在主线程用。
 */
final class Maker {
    /** 录音时念的话：六七秒，正好够做声音 */
    static String line(String lang) {
        return "ja".equals(lang) ? "今日はいい天気ですね。あとで少し、お散歩に行きませんか？帰りに、おいしいものでも食べましょう。" : "今天天气真好，我们出去走走吧。晚上想吃什么呀？我来做饭给你吃。";
    }

    interface Emit { void send(String type, String text); }

    private static final int RATE = 48000, LONGEST = 20; // 秒
    private final Context ctx;
    private final Narrator narrator;
    private final Emit emit;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private int round;              // 每次录音一个号，过期的结果不理
    private String lang;
    private Rec rec;
    private SpeechRecognizer sr;
    private Sound.Clip src;         // 导入的声音，等着截
    private float[] pcm;            // 修整好的那段，等着做
    private int hz;                 // 它的采样率
    private boolean read;           // 是照着屏幕念的
    private AudioTrack play;

    Maker(Context c, Narrator n, Emit e) { ctx = c; narrator = n; emit = e; }

    private boolean working;        // 正在录、读文件、听写或制作；停下来等用户时不算
    boolean busy() { return working; }

    // ---------- 录音 ----------
    private final class Rec extends Thread {
        final AudioRecord r; final short[] all = new short[RATE * LONGEST]; final int my; int n; volatile boolean on = true;
        Rec(AudioRecord r, int my) { super("voice-rec"); this.r = r; this.my = my; }
        @Override public void run() {
            try {
                while (on && n < all.length) {
                    int k = r.read(all, n, Math.min(RATE / 12, all.length - n));
                    if (k <= 0) break;
                    double s = 0; for (int i = n; i < n + k; i++) s += (double) all[i] * all[i];
                    n += k;
                    final int v = (int) Math.max(0, Math.min(100, 100 + 2 * (10 * Math.log10(s / k / (32768.0 * 32768.0) + 1e-10) + 10)));
                    ui.post(() -> { if (my == round && on) emit.send("level", String.valueOf(v)); });
                }
            } finally { try { r.stop(); } catch (IllegalStateException ignored) {} r.release(); }
            final boolean full = on && n >= all.length;
            ui.post(() -> { if (my == round && (full || !on)) recorded(this); else if (my == round) fail("audio-capture"); });
        }
    }

    @android.annotation.SuppressLint("MissingPermission") // 调用前 MainActivity 已经要过权限
    void start(String lang) {
        cancel();
        this.lang = "ja".equals(lang) ? "ja" : "zh";
        working = true;
        AudioRecord r = null;
        try {
            r = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, RATE);
            if (r.getState() == AudioRecord.STATE_INITIALIZED) r.startRecording();
        } catch (Exception ignored) {}
        if (r == null || r.getState() != AudioRecord.STATE_INITIALIZED || r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) { if (r != null) r.release(); fail("audio-capture"); return; }
        rec = new Rec(r, round);
        rec.start();
        emit.send("recording", "");
    }

    void stop() { if (rec != null) rec.on = false; }

    /** 全部放弃 */
    void cancel() { halt(); src = null; pcm = null; }

    /** 停下正在做的事；导入的文件还留着，可以重新截 */
    private void halt() {
        round++;
        working = false;
        if (rec != null) { rec.on = false; rec = null; }
        if (sr != null) { sr.destroy(); sr = null; }
        quiet();
    }

    // ---------- 导入 ----------
    /** 读选中的文件。读好了发 opened：总秒数、是不是只取了前面一截、波形 */
    void open(android.net.Uri uri, String lang) {
        cancel();
        this.lang = "ja".equals(lang) ? "ja" : "zh";
        working = true;
        final int my = round;
        emit.send("opening", "");
        new Thread(() -> {
            Sound.Clip c = null;
            try { c = Sound.read(ctx, uri, () -> my != round); } catch (Exception | OutOfMemoryError ignored) {}
            final Sound.Clip got = c;
            final String info = got == null ? "" : got.info();
            ui.post(() -> {
                if (my != round) return;
                if (got == null) { fail("unreadable"); return; }
                working = false; src = got;
                emit.send("opened", info);
            });
        }, "voice-open").start();
    }

    /** 用截出来的这一段 */
    void use(double from, double len) {
        if (src == null || working) return;
        quiet();
        int a = (int) (Math.max(0, from) * src.hz), b = (int) Math.min(src.n, a + (long) (Math.min(LONGEST, len) * src.hz));
        working = true; read = false;
        prepare(src.pcm, Math.min(a, b), b, src.hz);
    }

    /** 听一下：from 小于 0 时听修整好的那段 */
    void play(double from, double len) {
        quiet();
        float[] x = pcm; int rate = hz;
        if (from >= 0) {
            if (src == null) return;
            int a = (int) Math.min(src.n, from * src.hz), b = (int) Math.min(src.n, a + (long) (len * src.hz));
            x = new float[b - a]; rate = src.hz;
            for (int i = 0; i < x.length; i++) x[i] = src.pcm[a + i] / 32768f;
        }
        if (x == null || x.length < rate / 10) return;
        try {
            play = new AudioTrack.Builder().setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(x.length * 4)
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setAudioAttributes(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build()).build();
            play.write(x, 0, x.length, AudioTrack.WRITE_BLOCKING);
            play.play();
        } catch (Exception e) { quiet(); }
    }

    void quiet() { if (play != null) { play.release(); play = null; } }

    private void fail(String why) { halt(); emit.send("error", why); }

    // ---------- 修整：去掉头尾的安静，调到合适的音量 ----------
    private void recorded(Rec x) {
        rec = null; read = true;
        prepare(x.all, 0, x.n, RATE);
    }

    private void prepare(short[] all, int start, int end, int rate) {
        int hop = rate / 50, m = (end - start) / hop;
        if (m < 25) { fail("short"); return; }
        double[] p = new double[m], sorted;
        for (int h = 0; h < m; h++) { double s = 0; for (int i = h * hop; i < (h + 1) * hop; i++) s += (double) all[start + i] * all[start + i]; p[h] = 10 * Math.log10(s / hop / (32768.0 * 32768.0) + 1e-10); }
        sorted = p.clone(); java.util.Arrays.sort(sorted);
        double loud = sorted[(int) (m * 0.9)], floor = sorted[(int) (m * 0.05)], gate = read ? Math.max(loud - 28, floor + 6) : loud - 28; // 导入的可能垫着音乐或没有停顿，不看底噪
        int a = 0, b = m - 1;
        while (a < m - 3 && !(p[a] > gate && p[a + 1] > gate && p[a + 2] > gate)) a++;   // 连着三段都有声音才算开口，不理按键声
        while (b > a + 3 && !(p[b] > gate && p[b - 1] > gate && p[b - 2] > gate)) b--;
        if (loud < -60) { fail("no-speech"); return; }
        if ((b - a) / 50.0 < 2) { fail("short"); return; }
        if (read && loud - floor < 15) { fail("noisy"); return; }
        int from = Math.max(0, a - 6) * hop, to = Math.min(m, b + 9) * hop;
        float[] pcm = new float[to - from]; // 和成员同名：修整好了才放进去
        double s = 0; int c = 0; float top = 0;
        for (int h = a; h <= b; h++) if (p[h] > gate) { s += Math.pow(10, p[h] / 10); c++; }
        for (int i = 0; i < pcm.length; i++) { pcm[i] = all[start + from + i] / 32768f; top = Math.max(top, Math.abs(pcm[i])); }
        float g = (float) Math.min(0.9 / Math.max(top, 1e-4), Math.pow(10, (-20 - 10 * Math.log10(s / Math.max(1, c))) / 20));
        for (int i = 0; i < pcm.length; i++) pcm[i] *= g;
        this.pcm = pcm; hz = rate;
        emit.send("checking", "");
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)) check(pcm, true); else heard("");
    }

    // ---------- 听写录音里说的话 ----------
    private void check(float[] pcm, boolean again) {
        final int my = round;
        final int n = (int) (pcm.length * 16000L / hz);
        final byte[] b = new byte[n * 2 + 16000]; // 换成 16k，每个点取它那一小段的平均；末尾补半秒安静
        for (int i = 0; i < n; i++) {
            int f = (int) (i * (long) hz / 16000), t = Math.max(f + 1, (int) ((i + 1) * (long) hz / 16000)); float s = 0;
            for (int k = f; k < t && k < pcm.length; k++) s += pcm[k];
            int v = (int) (s / (t - f) * 32767); b[2 * i] = (byte) v; b[2 * i + 1] = (byte) (v >> 8);
        }
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createPipe(); } catch (java.io.IOException e) { heard(""); return; }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang.equals("ja") ? "ja-JP" : "cmn-Hans-CN");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0]);
        i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1);
        i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
        i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000);
        i.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE); // 中间停顿也接着听，送完才算完
        sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx);
        sr.setRecognitionListener(new RecognitionListener() {
            final StringBuilder said = new StringBuilder(); String part = "";
            private void seg(Bundle r) { String t = first(r); said.append(t.isEmpty() ? part : t); part = ""; }
            private void end() { if (my == round && sr != null) { sr.destroy(); sr = null; heard(said + part); } }
            @Override public void onPartialResults(Bundle r) { String t = first(r); if (!t.isEmpty()) part = t; }
            @Override public void onSegmentResults(Bundle r) { seg(r); }
            @Override public void onEndOfSegmentedSession() { end(); }
            @Override public void onResults(Bundle r) { seg(r); end(); }
            @Override public void onError(int code) {
                if (my != round || sr == null) return;
                android.util.Log.i("lcvoice", "听写出错 " + code);
                if (code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || said.length() + part.length() > 0) end();
                else if (again && code != 12 && code != 13) { // 识别服务刚换语言时偶尔会出一次错：等一下再来
                    sr.destroy(); sr = null;
                    ui.postDelayed(() -> { if (my == round) check(pcm, false); }, 600);
                } else { sr.destroy(); sr = null; heard(""); } // 没有语言包等：让用户自己填
            }
            @Override public void onReadyForSpeech(Bundle r) { try { pipe[0].close(); } catch (java.io.IOException ignored) {} }
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float v) {}
            @Override public void onBufferReceived(byte[] x) {}
            @Override public void onEndOfSpeech() {}
            @Override public void onEvent(int t, Bundle x) {}
        });
        sr.startListening(i);
        new Thread(() -> {
            try (OutputStream w = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                for (int at = 0; at < b.length && my == round; at += 6400) { w.write(b, at, Math.min(6400, b.length - at)); Thread.sleep(50); } // 四倍速送，太快会漏
            } catch (Exception ignored) {}
        }, "voice-check").start();
        ui.postDelayed(() -> { if (my == round && sr != null) { sr.destroy(); sr = null; heard(""); } }, 20000);
    }

    private static String first(Bundle b) {
        ArrayList<String> r = b == null ? null : b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return r == null || r.isEmpty() ? "" : r.get(0);
    }

    private static String plain(String s) { return Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "").replace("私", "わたし"); }

    /** 念的和屏幕上的有多像，0 到 1 */
    static double like(String want, String got) {
        String a = plain(want), b = plain(got);
        int[] d = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) d[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int prev = d[0]; d[0] = i;
            for (int j = 1; j <= b.length(); j++) { int t = d[j]; d[j] = Math.min(Math.min(d[j] + 1, d[j - 1] + 1), prev + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1)); prev = t; }
        }
        return 1 - d[b.length()] / (double) Math.max(1, a.length());
    }

    /** 听写完了：照着屏幕念得差不多就直接用屏幕上的原文，否则把听到的交给用户改 */
    private void heard(String raw) {
        String said = raw.replaceAll("\\s*[“”\"]+\\s*", "，").replaceAll("^[，\\s]+|[，\\s]+$", ""); // 系统听写偶尔在停顿处冒出引号
        if (read && like(line(lang), said) >= 0.7) { make(line(lang)); return; }
        working = false;
        emit.send("text", said);
    }

    /** 用这段声音和它的原文做音色 */
    void make(String text) {
        if (pcm == null) return;
        quiet();
        working = true;
        emit.send("making", "");
        final int my = round;
        narrator.make(lang, text, pcm, hz, (id, err) -> {
            if (my != round) { if (err.isEmpty()) narrator.voices.remove(id); return; } // 等的时候取消了
            working = false;
            if (err.isEmpty()) emit.send("done", id); else emit.send("failed", err);
        });
    }
}
