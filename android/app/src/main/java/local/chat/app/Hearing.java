package local.chat.app;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 自带的语音识别（Cohere Transcribe 2.0 Nano）在界面这边的管家：下载模型、启动和释放识别进程、排队听写。
 * 用不了或听不出时回空字符串，由调用的人改用系统识别的结果。除了下载都在主线程用。
 */
final class Hearing {
    static final class Part {
        final String name, sha; final long bytes;
        Part(String name, long bytes, String sha) { this.name = name; this.bytes = bytes; this.sha = sha; }
        File in(File dir) { return new File(dir, name); }
    }
    static final Part TEXT = new Part("cohere-transcribe-2.0-nano-Q8_0.gguf", 89564544L, "f74c2d3aad7fd4d21a35d4f073c52f773174f23f08e45714310defbc5ca711b7");
    static final Part AUDIO = new Part("mmproj-cohere-transcribe-2.0-nano-Q8_0.gguf", 383457888L, "8d63b09ac86cea21f190e35a3e7dabd0a1357499590fa9c7984c6e72c51ef90c");
    private static final Part[] PARTS = {TEXT, AUDIO};
    private static final String FROM = "https://huggingface.co/ggml-org/cohere-transcribe-2.0-nano-GGUF/resolve/b136349f147af4160b079e667e00601eda37a4a8/";
    private static final long MIN_FREE = 1200L << 20, WAIT = 5000, IDLE = 5 * 60000L, IDLE_BACK = 60000L;

    private final Context app;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), this::handle));
    private final Map<Integer, Consumer<String>> pending = new LinkedHashMap<>();
    private final List<Message> early = new ArrayList<>(); // 还没连上识别进程时先存着
    private Messenger service;
    private boolean bound, ready, back, held;
    private int seq, crashes;
    private String error = "";

    private final Fetch fetch = new Fetch();
    private volatile boolean downloading;
    private volatile long got;
    private volatile String downErr = "";

    Hearing(Context c) { app = c.getApplicationContext(); }

    private File dir() { return new File(app.getFilesDir(), "ear"); }
    private SharedPreferences prefs() { return app.getSharedPreferences("ear", Context.MODE_PRIVATE); }
    boolean have() { for (Part p : PARTS) if (p.in(dir()).length() != p.bytes) return false; return true; }
    private boolean on() { return prefs().getBoolean("on", true); }
    boolean usable() { return on() && crashes < 2 && have(); }
    void use(boolean v) { prefs().edit().putBoolean("on", v).apply(); crashes = 0; error = ""; if (!v) release(); }

    JSONObject info() {
        JSONObject j = new JSONObject();
        try {
            long all = 0, here = 0;
            for (Part p : PARTS) { all += p.bytes; here += Math.max(p.in(dir()).length(), part(p).length()); }
            j.put("on", on()).put("have", have()).put("state", ready ? "ready" : bound ? "loading" : "off").put("error", error)
                .put("downloading", downloading).put("fraction", (downloading ? got : here) / (double) all).put("bytes", all).put("downErr", downErr);
        } catch (Exception ignored) {}
        return j;
    }

    // ---------- 听写 ----------
    /** 要开始听了：趁还在说话先把模型载好 */
    void warm() { if (usable() && connect()) touch(); }

    /** 按先后顺序回话，一定会回；回空字符串 = 没听出来或用不了 */
    void hear(byte[] pcm, Consumer<String> cb) {
        if (!usable() || !connect()) { release(); cb.accept(""); return; } // 前面还等着的先回空，顺序不乱
        ParcelFileDescriptor[] p;
        try { p = ParcelFileDescriptor.createPipe(); } catch (IOException e) { cb.accept(""); return; }
        int id = ++seq;
        pending.put(id, cb);
        Bundle b = new Bundle();
        b.putInt("id", id); b.putParcelable("pcm", p[0]);
        send(EarService.HEAR, b);
        new Thread(() -> { try (OutputStream o = new ParcelFileDescriptor.AutoCloseOutputStream(p[1])) { o.write(pcm); } catch (IOException ignored) {} }, "ear-send").start();
        ui.postDelayed(() -> { if (pending.containsKey(id)) fail("语音识别太久没有回应"); }, WAIT + pcm.length / 32 / 4);
        touch();
    }

    /** 去掉它偶尔多加的引号括号；中文日文里用全角标点 */
    static String clean(String t) {
        t = t.trim();
        if (t.length() > 2 && "(（".indexOf(t.charAt(0)) >= 0 && ")）".indexOf(t.charAt(t.length() - 1)) >= 0 && t.substring(1, t.length() - 1).matches("[^()（）]*")) t = t.substring(1, t.length() - 1).trim();
        if (t.startsWith("“") && t.endsWith("”") && t.indexOf('“', 1) < 0) t = t.substring(1, t.length() - 1).trim();
        else if (t.startsWith("“") && t.indexOf('”') < 0) t = t.substring(1).trim();
        boolean ja = t.matches("(?s).*[\\p{IsHiragana}\\p{IsKatakana}].*") && !t.matches("(?s).*[，的是这们吗].*");
        String cjk = "(?<=[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}ー”」])";
        return t.replaceAll(cjk + ",\\s*", ja ? "、" : "，").replaceAll(cjk + "\\?\\s*", "？").replaceAll(cjk + "!\\s*", "！").replaceAll("(?<=[。，？！])\\s+", "");
    }

    // ---------- 识别进程 ----------
    private final ServiceConnection link = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            if (!bound) return;
            service = new Messenger(b);
            Bundle d = new Bundle(); d.putString("dir", dir().getPath());
            Message load = Message.obtain(null, EarService.LOAD); load.setData(d); load.replyTo = inbox;
            post(load);
            List<Message> l = new ArrayList<>(early);
            early.clear();
            for (Message m : l) post(m);
        }
        @Override public void onServiceDisconnected(ComponentName n) { if (bound) fail("语音识别意外退出了"); }
        @Override public void onBindingDied(ComponentName n) { if (bound) fail("语音识别意外退出了"); }
    };

    private boolean connect() {
        if (bound) return true;
        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        app.getSystemService(ActivityManager.class).getMemoryInfo(mem);
        if (mem.availMem < MIN_FREE) { error = "内存不够，先用系统识别"; return false; }
        bound = app.bindService(new Intent(app, EarService.class), link, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        if (!bound) { try { app.unbindService(link); } catch (Exception ignored) {} error = "语音识别启动不了"; }
        return bound;
    }

    private void send(int what, Bundle b) {
        Message m = Message.obtain(null, what);
        m.setData(b); m.replyTo = inbox;
        if (service == null) early.add(m); else post(m);
    }

    private void post(Message m) { try { service.send(m); } catch (Exception e) { ui.post(() -> { if (bound) fail("语音识别意外退出了"); }); } }

    private boolean handle(Message m) {
        if (m.what == EarService.READY) { ready = true; error = ""; return true; }
        if (m.what == EarService.FAIL) { fail(m.getData().getString("text")); return true; }
        if (m.what != EarService.TEXT) return false;
        Consumer<String> cb = pending.remove(m.getData().getInt("id"));
        crashes = 0;
        touch();
        if (cb != null) cb.accept(clean(m.getData().getString("text", "")));
        return true;
    }

    /** 出错：等着的都回空，改用系统识别的结果；连着两次就不再试，等用户在设置里重新打开 */
    private void fail(String why) { crashes++; release(); error = why; }

    void release() {
        ui.removeCallbacks(idle);
        early.clear(); ready = false; service = null;
        if (bound) { bound = false; try { app.unbindService(link); } catch (Exception ignored) {} }
        List<Consumer<String>> l = new ArrayList<>(pending.values());
        pending.clear();
        for (Consumer<String> c : l) c.accept("");
    }

    // ---- 一阵不用就释放内存；通话中不释放 ----
    private final Runnable idle = () -> { if (pending.isEmpty() && !held) release(); else touch(); };
    private void touch() { ui.removeCallbacks(idle); if (bound) ui.postDelayed(idle, back ? IDLE_BACK : IDLE); }
    void hold(boolean v) { held = v; touch(); }
    void background(boolean v) { back = v; touch(); }

    // ---------- 下载 ----------
    private File part(Part p) { return new File(dir(), p.name + ".part"); }

    void download(boolean go) {
        if (!go) { fetch.stop(); downloading = false; return; }
        if (downloading || have()) return;
        downloading = true; downErr = "";
        fetch.start("ear-download", on -> {
            try {
                dir().mkdirs();
                long done = 0;
                for (Part p : PARTS) { got = done; long before = done; if (p.in(dir()).length() != p.bytes) Fetch.get(FROM + p.name, part(p), p.in(dir()), p.bytes, p.sha, on, n -> got = before + n); if (!on.getAsBoolean()) return; done += p.bytes; }
            } catch (IOException e) { if (on.getAsBoolean()) downErr = "没下载下来，检查一下网络";
            } catch (IllegalStateException e) { downErr = e.getMessage();
            } finally { if (on.getAsBoolean()) downloading = false; }
            ui.post(() -> { crashes = 0; error = ""; });
        });
    }

    void remove() {
        fetch.stop(); downloading = false; release();
        fetch.start("ear-remove", on -> { for (Part p : PARTS) { p.in(dir()).delete(); part(p).delete(); } });
    }
}
