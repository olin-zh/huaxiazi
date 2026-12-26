package local.chat.app;

/** 语音识别的本地库（liblcasr.so，接口层源码在 asr/app）。只在 :ear 进程里用 */
final class Ear {
    static { System.loadLibrary("lcasr"); }

    private Ear() {}

    /** 返回原因，空 = 载好了 */
    static native byte[] load(byte[] text, byte[] audio, int threads);
    /** 16 kHz 单声道，语言留空 = 自动判断。返回 null = 出错或停不下来，结果不能用 */
    static native byte[] run(short[] pcm, byte[] lang);
}
