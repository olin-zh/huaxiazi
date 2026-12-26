package local.chat.app;

/** 合成声音的本地库（liblcvoice.so，NeuTTS 引擎，接口层源码在 neutts/app）。只在 :voice 进程里用 */
final class Synth {
    interface Sink { /** 24 kHz 单声道；返回 false 就停下 */ boolean chunk(float[] pcm); }

    static { System.loadLibrary("lcvoice"); }

    private Synth() {}

    static byte[] b(String s) { return s.getBytes(java.nio.charset.StandardCharsets.UTF_8); }

    /** 返回原因，空 = 载好了 */
    static native byte[] load(byte[] dir, int threads);
    /** 0 念完，1 被停掉，-1 出错 */
    static native int say(byte[] text, byte[] lang, byte[] vpath, byte[] vtext, byte[] vlang, Sink sink);
    /** 用录音做音色，写到 vpath；返回原因，空 = 做好了 */
    static native byte[] make(byte[] encoder, float[] pcm, int rate, byte[] vpath, byte[] vtext, byte[] vlang);
    static native void stop();
}
