package local.chat.app;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 合成并播放声音，单独一个进程（:voice）：约占 210 MB 内存，出错也不影响聊天；不用时解除绑定，进程退出，内存全部还回去。
 * 一个线程合成，一个线程播放。边合成边播，按实际速度决定先攒多少再开始，免得中间断开。
 */
public class SynthService extends Service {
    // 收到的
    static final int LOAD = 1, SAY = 2, STOP = 3, WARM = 4, MAKE = 5;
    // 发出的
    static final int READY = 11, DONE = 12, FAIL = 13, MADE = 14, LEVEL = 15;
    private static final int THREADS = 2;           // 实测 2 个和 4 个一样快，还少跟语言模型抢
    private static final int RATE = 24000;
    private static final int AHEAD = RATE * 30;     // 最多提前做好多少
    private static final int GAP = RATE * 16 / 100; // 两句之间停一下

    private static final class Clip {
        final String id, text, lang; final Bundle who; final int gen;
        final Deque<float[]> q = new ArrayDeque<>();
        int got;            // 已经合成的长度
        long first;         // 第一段声音到手的时间
        int firstLen;
        boolean done;
        Clip(String id, String text, String lang, Bundle who, int gen) { this.who = who; this.id = id; this.text = text; this.lang = lang; this.gen = gen; }
    }

    private final Object lock = new Object();
    private final Deque<Clip> jobs = new ArrayDeque<>(), playing = new ArrayDeque<>();
    private final Deque<Bundle> warm = new ArrayDeque<>(), makes = new ArrayDeque<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Messenger client;
    private boolean loaded;
    private boolean debug, quit;
    private int gen;
    private double speed = 0.1;     // 合成 1 秒声音要几秒
    private AudioTrack track;
    private long written;           // 这次播放写进去多少
    private double loud; private int loudN; // 正在量的一小段有多响

    @Override
    public IBinder onBind(Intent i) {
        debug = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        return new Messenger(new Handler(Looper.getMainLooper(), this::handle)).getBinder();
    }

    @Override
    public boolean onUnbind(Intent i) {
        // 载着的模型没法一点点放，直接结束进程最干净
        android.os.Process.killProcess(android.os.Process.myPid());
        return false;
    }

    private boolean handle(Message m) {
        Bundle b = m.getData();
        synchronized (lock) {
            switch (m.what) {
                case LOAD:
                    client = m.replyTo;
                    if (loaded) return true;
                    loaded = true;
                    new Thread(this::synthLoop, "lc-synth").start();
                    new Thread(this::playLoop, "lc-play").start();
                    break;
                case SAY: {
                    Clip c = new Clip(b.getString("id"), b.getString("text"), b.getString("lang"), b, gen);
                    jobs.add(c); playing.add(c);
                    break;
                }
                case WARM: warm.add(b); break;
                case MAKE: makes.add(b); break;
                case STOP:
                    gen++; jobs.clear(); playing.clear(); warm.clear();
                    if (loaded) Synth.stop();
                    if (track != null) { track.pause(); track.flush(); written = 0; }
                    break;
                default: return false;
            }
            lock.notifyAll();
        }
        return true;
    }

    private void send(int what, String key, String v) {
        try { Message m = Message.obtain(null, what); Bundle b = new Bundle(); b.putString(key, v); m.setData(b); client.send(m); } catch (Exception ignored) {}
    }

    // ---------- 合成 ----------
    private void synthLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        long t0 = SystemClock.elapsedRealtime();
        String err;
        try { err = new String(Synth.load(Synth.b(new File(getFilesDir(), "voice").getPath()), THREADS), java.nio.charset.StandardCharsets.UTF_8); }
        catch (Throwable t) { err = String.valueOf(t.getMessage()); }
        if (!err.isEmpty()) { send(FAIL, "why", err); return; }
        log("载入 " + (SystemClock.elapsedRealtime() - t0) + " ms");
        send(READY, "", "");
        while (true) {
            Clip c = null; Bundle w = null, k = null; int g;
            synchronized (lock) {
                while (!quit && jobs.isEmpty() && warm.isEmpty() && makes.isEmpty()) waitFor(0);
                while (!quit && makes.isEmpty() && ahead() > AHEAD) waitFor(300); // 长文朗读：别一口气全做完，停下时白费电
                if (quit) return;
                if (jobs.isEmpty() && warm.isEmpty() && makes.isEmpty()) continue; // 等的时候被停掉了
                g = gen;
                if (!makes.isEmpty()) k = makes.poll(); else if (!jobs.isEmpty()) c = jobs.poll(); else w = warm.poll();
            }
            if (k != null) make(k);
            else if (w != null) { // 热身：第一句要多花一点时间，趁还没开口先做掉
                t0 = SystemClock.elapsedRealtime();
                String l = w.getString("lang");
                Synth.say(Synth.b("ja".equals(l) ? "はい。" : "你好。"), Synth.b(l), who(w, "vpath"), who(w, "vtext"), who(w, "vlang"), pcm -> { synchronized (lock) { return g == gen; } });
                log("热身 " + l + " " + (SystemClock.elapsedRealtime() - t0) + " ms");
            } else synth(c, g);
        }
    }

    private static byte[] who(Bundle b, String k) { return Synth.b(b.getString(k)); }

    /** 用录音做音色（约 3 秒）。录音经管道送来，不落到文件里 */
    private void make(Bundle b) {
        long t0 = SystemClock.elapsedRealtime();
        String err;
        try (InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(b.getParcelable("pcm", android.os.ParcelFileDescriptor.class))) {
            java.nio.FloatBuffer f = java.nio.ByteBuffer.wrap(in.readAllBytes()).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
            float[] pcm = new float[f.remaining()]; f.get(pcm);
            err = new String(Synth.make(Synth.b(new File(getFilesDir(), "voice/neutts-voice-encoder-q8_0.gguf").getPath()), pcm, b.getInt("rate"), who(b, "vpath"), who(b, "vtext"), who(b, "vlang")), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { err = String.valueOf(e.getMessage()); }
        log("做声音 " + (SystemClock.elapsedRealtime() - t0) + " ms " + err);
        send(MADE, "why", err);
    }

    private void synth(Clip c, int g) {
        long t0 = SystemClock.elapsedRealtime();
        int rc = Synth.say(Synth.b(c.text), Synth.b(c.lang), who(c.who, "vpath"), who(c.who, "vtext"), who(c.who, "vlang"), pcm -> {
            synchronized (lock) {
                if (g != gen) return false;
                if (c.got == 0) { c.first = SystemClock.elapsedRealtime(); c.firstLen = pcm.length; }
                c.got += pcm.length; c.q.add(pcm);
                lock.notifyAll();
                return true;
            }
        });
        synchronized (lock) {
            if (g != gen) return;
            if (rc != 0 || c.got == 0) { send(FAIL, "why", rc != 0 ? "合成出错" : "没有声音"); jobs.clear(); playing.clear(); gen++; lock.notifyAll(); return; }
            c.done = true;
            // 只算开口以后的速度，不算开口前的准备
            if (c.got - c.firstLen > RATE) speed = 0.5 * speed + 0.5 * (SystemClock.elapsedRealtime() - c.first) / ((c.got - c.firstLen) * 1000.0 / RATE);
            lock.notifyAll();
        }
        log(String.format(java.util.Locale.US, "第一声 %d ms，%.1f 秒语音，用时 %.1f 秒，近期速度 %.2f：%s", c.first - t0, c.got / (double) RATE, (SystemClock.elapsedRealtime() - t0) / 1000.0, speed, c.text));
    }

    // ---------- 播放 ----------
    private int ahead() { int n = 0; for (Clip c : playing) n += left(c); return n; }

    private static int left(Clip c) { int n = 0; for (float[] f : c.q) n += f.length; return n; }

    /** 攒够多少再开始：剩下的部分按现在的速度边放边做，刚好不断 */
    private int need(Clip c) {
        double v = speed;
        long ms = SystemClock.elapsedRealtime() - c.first;
        if (c.got - c.firstLen > RATE / 2) v = Math.max(v, ms / ((c.got - c.firstLen) * 1000.0 / RATE)); // 这一句眼下的速度
        double rest = Math.max(0.5, Reading.seconds(c.text, c.lang) - (c.got - left(c)) / (double) RATE);
        return (int) (RATE * Math.min(4, 0.25 + rest * Math.max(0, v - 0.9)));
    }

    private void open() {
        if (track != null) return;
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(RATE / 2 * 4).build();
        track.setStartThresholdInFrames(1); // 很短的一句也马上出声，不等缓冲填满
    }

    private void playLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        while (true) {
            Clip c; int g;
            synchronized (lock) {
                while (!quit && playing.isEmpty()) waitFor(0);
                if (quit) return;
                c = playing.peek(); g = c.gen;
                if (g != gen) { playing.poll(); continue; }
            }
            boolean hold = true;
            while (true) {
                float[] f;
                synchronized (lock) {
                    while (g == gen && !c.done && (c.q.isEmpty() || (hold && left(c) < need(c)))) {
                        if (!hold && c.q.isEmpty() && drained()) { hold = true; log("断了一下，重新攒"); }
                        waitFor(30);
                    }
                    if (g != gen) break;
                    if (hold && c.q.size() > 0) log(String.format(java.util.Locale.US, "开始放，攒了 %.2f 秒%s", left(c) / (double) RATE, c.done ? "（整句）" : ""));
                    hold = false;
                    f = c.q.poll();
                }
                if (f == null) break; // 这一句放完了
                write(f, g, c.who.getBoolean("level"));
            }
            synchronized (lock) {
                if (g != gen) continue;
                playing.poll();
                final long end = written;
                ui.post(() -> ended(c.id, g, end));
            }
            write(new float[GAP], g, c.who.getBoolean("level"));
        }
    }

    private boolean drained() { return track != null && written - track.getPlaybackHeadPosition() <= 0; }

    // 一小段一小段地写，随时能停
    private void write(float[] f, int g, boolean meter) {
        for (int at = 0; at < f.length; ) {
            int n;
            synchronized (lock) {
                if (g != gen) return;
                open();
                if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
                n = track.write(f, at, Math.min(2400, f.length - at), AudioTrack.WRITE_NON_BLOCKING);
                if (n < 0) { track.release(); track = null; written = 0; continue; } // 换了耳机之类，重开一个
                if (meter) meter(f, at, n, g);
                written += n; at += n;
                if (n == 0) waitFor(15);
            }
        }
    }

    /** 通话页的声波条：每 50 毫秒量一次音量，等喇叭真正放到那里再报（0–1） */
    private void meter(float[] f, int at, int n, int g) {
        for (int i = 0; i < n; i++) {
            loud += f[at + i] * f[at + i];
            if (++loudN < RATE / 20) continue;
            float v = (float) Math.max(0, Math.min(1, (10 * Math.log10(loud / loudN + 1e-10) + 42) / 30));
            loud = 0; loudN = 0;
            ui.postDelayed(() -> {
                synchronized (lock) { if (g != gen) return; }
                try { Message m = Message.obtain(null, LEVEL); Bundle b = new Bundle(); b.putFloat("v", v); m.setData(b); client.send(m); } catch (Exception ignored) {}
            }, Math.max(0, (written + i - track.getPlaybackHeadPosition()) * 1000 / RATE));
        }
    }

    /** 喇叭里真正放到这一句的结尾，才算念完 */
    private void ended(String id, int g, long end) {
        synchronized (lock) {
            if (g != gen) return;
            long wait = track == null ? 0 : end - track.getPlaybackHeadPosition();
            if (wait > 0) { ui.postDelayed(() -> ended(id, g, end), Math.max(10, wait * 1000 / RATE)); return; }
            if (playing.isEmpty() && track != null) ui.postDelayed(() -> { synchronized (lock) { if (g == gen && playing.isEmpty() && drained()) { track.pause(); track.flush(); written = 0; } } }, 400);
        }
        send(DONE, "id", id);
    }

    private void waitFor(long ms) { try { lock.wait(ms); } catch (InterruptedException ignored) {} }

    private void log(String s) { if (debug) Log.i("lcvoice", s); }
}
