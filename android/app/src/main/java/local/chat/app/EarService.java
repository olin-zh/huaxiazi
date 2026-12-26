package local.chat.app;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** 听写一段录音，单独一个进程（:ear）：约占 0.7 GB 内存，出错也不影响聊天；不用时解除绑定，进程退出 */
public class EarService extends Service {
    static final int LOAD = 1, HEAR = 2;           // 收到的
    static final int READY = 11, TEXT = 12, FAIL = 13; // 发出的
    private static final int THREADS = 4;           // 平板实测一句 0.15–0.35 秒

    private boolean debug, ok;

    @Override
    public IBinder onBind(Intent i) {
        debug = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        HandlerThread t = new HandlerThread("lc-ear");
        t.start();
        return new Messenger(new Handler(t.getLooper(), this::handle)).getBinder();
    }

    @Override
    public boolean onUnbind(Intent i) {
        android.os.Process.killProcess(android.os.Process.myPid()); // 载着的模型直接随进程还回去
        return false;
    }

    private boolean handle(Message m) {
        Bundle b = m.getData(), r = new Bundle();
        int what;
        if (m.what == LOAD) {
            File d = new File(b.getString("dir"));
            String err = new String(Ear.load(Hearing.TEXT.in(d).getPath().getBytes(StandardCharsets.UTF_8), Hearing.AUDIO.in(d).getPath().getBytes(StandardCharsets.UTF_8), THREADS), StandardCharsets.UTF_8);
            ok = err.isEmpty();
            r.putString("text", err);
            what = ok ? READY : FAIL;
        } else if (m.what == HEAR) {
            long t = SystemClock.elapsedRealtime();
            short[] pcm = null;
            ParcelFileDescriptor p = b.getParcelable("pcm", ParcelFileDescriptor.class);
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(p)) {
                byte[] a = in.readAllBytes();
                pcm = new short[a.length / 2];
                ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
            } catch (Exception ignored) {}
            byte[] s = ok && pcm != null && pcm.length > 1600 ? Ear.run(pcm, new byte[0]) : null;
            String text = s == null ? "" : new String(s, StandardCharsets.UTF_8);
            r.putInt("id", b.getInt("id")); r.putString("text", text);
            if (debug) Log.i("lcear", "听写 " + (pcm == null ? 0 : pcm.length / 16) + " 毫秒的声音，用了 " + (SystemClock.elapsedRealtime() - t) + " 毫秒：" + (s == null ? "（不能用）" : text));
            what = TEXT;
        } else return false;
        try { Message o = Message.obtain(null, what); o.setData(r); m.replyTo.send(o); } catch (Exception ignored) {}
        return true;
    }
}
