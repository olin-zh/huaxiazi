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

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自定义声音在界面这边的管家：启动和释放语音进程、排队，出错时把没念完的交回系统声音。都在主线程用。
 */
final class Narrator {
    interface Host { void done(String id); void level(float v); void fallback(List<String[]> rest); }

    private static final long MIN_FREE = 600L << 20; // 语音约占 210 MB，留点余地
    private static final long IDLE = 5 * 60000L, IDLE_BACK = 60000L;

    private final Context app;
    private final Host host;
    final VoicePack pack;
    final Voices voices;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), this::handle));
    private final Map<String, String[]> pending = new LinkedHashMap<>(); // 编号 → 文字、语言、念完要报的编号
    private final List<Message> early = new ArrayList<>(); // 还没连上语音进程时先存着
    private int seq, crashes;
    private boolean bound, ready, broken, held, back;
    private Messenger service;
    private volatile String error = "";
    Narrator(Context c, Host h) { app = c.getApplicationContext(); host = h; pack = new VoicePack(app); voices = new Voices(app, pack.voices); }

    private SharedPreferences prefs() { return app.getSharedPreferences("voice", Context.MODE_PRIVATE); }
    /** 下载过语音包才有；没有就用系统声音 */
    boolean have() { return voices.any() && pack.have(); }
    private boolean on() { return prefs().getBoolean("on", true); }
    void use(boolean v) { prefs().edit().putBoolean("on", v).apply(); broken = false; crashes = 0; error = ""; if (!v) release(); }

    JSONObject info() {
        JSONObject j = new JSONObject();
        try {
            pack.info(j);
            j.put("on", on()).put("have", have()).put("error", error);
            voices.info(j);
            j.put("state", ready ? "ready" : bound ? "loading" : "off");
        } catch (Exception ignored) {}
        return j;
    }

    // ---------- 念 ----------
    /** 收下这段就返回 true；不能用自定义声音时返回 false，由系统声音念 */
    boolean say(String text, String lang, String id) {
        if (!usable() || !connect()) return false;
        List<String> s = Reading.split(text);
        if (s.isEmpty()) s.add(text);
        for (int i = 0; i < s.size(); i++) {
            String k = String.valueOf(++seq);
            pending.put(k, new String[]{s.get(i), lang, i == s.size() - 1 ? id : ""});
            Bundle b = new Bundle();
            b.putString("id", k); b.putString("lang", lang); b.putString("text", Reading.normalize(s.get(i), lang)); b.putBoolean("level", held); voices.fill(b, lang);
            send(SynthService.SAY, b);
        }
        touch();
        return true;
    }

    private boolean usable() { return on() && !broken && have(); }

    /** 要开始通话了：先载好、热好身，开口就不用等 */
    void warm(String lang) {
        if (crashes < 2) broken = false;
        if (!usable() || !connect()) return;
        for (String l : new String[]{lang, "ja".equals(lang) ? "zh" : "ja"}) { Bundle b = new Bundle(); b.putString("lang", l); voices.fill(b, l); send(SynthService.WARM, b); }
        touch();
    }

    void hush() {
        pending.clear(); early.removeIf(m -> m.what == SynthService.SAY);
        if (crashes < 2) broken = false;
        if (service != null) send(SynthService.STOP, new Bundle());
    }

    boolean busy() { return !pending.isEmpty(); }

    // ---------- 做新声音 ----------
    interface Made { void on(String id, String err); }
    private Made made;
    private String madeId, madeLang, madeText;

    /** 用录音做一个声音，做好后已经存进列表。选的是系统声音时也能做 */
    void make(String lang, String text, float[] pcm, int rate, Made cb) {
        if (made != null) { cb.on("", "上一个还没做完"); return; }
        if (!have()) { cb.on("", "要先下载语音包"); return; }
        if (!connect()) { cb.on("", error); return; }
        android.os.ParcelFileDescriptor[] p;
        try { p = android.os.ParcelFileDescriptor.createPipe(); } catch (java.io.IOException e) { cb.on("", "存不进去"); return; }
        made = cb; madeId = "my-" + System.currentTimeMillis(); madeLang = lang; madeText = text;
        Bundle b = new Bundle();
        b.putString("vpath", voices.file(madeId).getPath()); b.putString("vtext", text); b.putString("vlang", lang);
        b.putInt("rate", rate); b.putParcelable("pcm", p[0]);
        send(SynthService.MAKE, b);
        new Thread(() -> {
            java.nio.ByteBuffer f = java.nio.ByteBuffer.allocate(pcm.length * 4).order(java.nio.ByteOrder.nativeOrder());
            f.asFloatBuffer().put(pcm);
            try (java.io.OutputStream o = new android.os.ParcelFileDescriptor.AutoCloseOutputStream(p[1])) { o.write(f.array()); } catch (java.io.IOException ignored) {}
        }, "voice-send").start();
    }

    private void madeDone(String err) {
        Made cb = made; String id = madeId;
        if (cb == null) return;
        made = null;
        if (err.isEmpty()) try { voices.add(id, madeLang, madeText); } catch (Exception e) { err = "存不进去"; }
        if (!err.isEmpty()) voices.file(id).delete();
        touch();
        cb.on(id, err);
    }

    // ---------- 语音进程 ----------
    private final ServiceConnection link = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            if (!bound) return;
            service = new Messenger(b);
            send(SynthService.LOAD, new Bundle());
            List<Message> l = new ArrayList<>(early);
            early.clear();
            for (Message m : l) post(m);
        }
        @Override public void onServiceDisconnected(ComponentName n) { if (bound) { crashes++; fail("语音程序意外退出了"); } }
        @Override public void onBindingDied(ComponentName n) { if (bound) fail("语音程序意外退出了"); }
    };

    private boolean connect() {
        if (bound) return true;
        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        app.getSystemService(ActivityManager.class).getMemoryInfo(mem);
        if (mem.availMem < MIN_FREE) { error = "内存不够，先用系统声音"; return false; }
        error = "";
        bound = app.bindService(new Intent(app, SynthService.class), link, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        if (!bound) { try { app.unbindService(link); } catch (Exception ignored) {} error = "语音程序启动不了"; }
        return bound;
    }

    private void send(int what, Bundle b) {
        Message m = Message.obtain(null, what);
        m.setData(b); m.replyTo = inbox;
        if (service == null) early.add(m); else post(m);
    }

    private void post(Message m) { try { service.send(m); } catch (Exception e) { fail("语音程序意外退出了"); } }

    private boolean handle(Message m) {
        if (m.what == SynthService.READY) { ready = true; return true; }
        if (m.what == SynthService.LEVEL) { host.level(m.getData().getFloat("v")); return true; }
        if (m.what == SynthService.MADE) { madeDone(m.getData().getString("why")); return true; }
        if (m.what == SynthService.FAIL) { crashes++; fail(m.getData().getString("why")); return true; }
        if (m.what != SynthService.DONE) return false;
        String[] p = pending.remove(m.getData().getString("id"));
        crashes = 0;
        touch();
        if (p != null && !p[2].isEmpty()) host.done(p[2]);
        return true;
    }

    /** 出错：没念完的交给系统声音，下一轮再试；连着两次就不再试，等用户重新打开 */
    private void fail(String why) {
        error = why; broken = true;
        List<String[]> rest = new ArrayList<>(pending.values());
        madeDone(why);
        release();
        if (!rest.isEmpty()) host.fallback(rest);
    }

    void downloadPack(boolean go) { if (go) { broken = false; crashes = 0; error = ""; } pack.download(go); }
    /** 删语音包：先让语音进程退出 */
    void removePack() { hush(); release(); pack.remove(); }

    void release() {
        madeDone("已取消");
        ui.removeCallbacks(idle);
        pending.clear(); early.clear(); ready = false; service = null;
        if (bound) { bound = false; try { app.unbindService(link); } catch (Exception ignored) {} }
    }

    // ---- 一阵不用就释放内存 ----
    private final Runnable idle = () -> { if (!busy() && !held && made == null) release(); else touch(); };
    private void touch() { ui.removeCallbacks(idle); if (bound) ui.postDelayed(idle, back ? IDLE_BACK : IDLE); }
    /** 通话中不释放 */
    void hold(boolean v) { held = v; touch(); }
    void background(boolean v) { back = v; touch(); }
}
