// 给 local.chat.app.Synth 用的接口层
#include "lcvoice.h"
#include <jni.h>

static JavaVM *          g_vm = nullptr;
static lcvoice::Core *   g_core = nullptr;
static std::atomic<bool> g_stop{ false };

static std::string str(JNIEnv * e, jbyteArray a) { std::string s((size_t) e->GetArrayLength(a), 0); e->GetByteArrayRegion(a, 0, (jsize) s.size(), (jbyte *) &s[0]); return s; }

// 声音从语音程序自己开的临时线程交过来，要先挂到虚拟机上，用完再摘掉
struct Env {
    JNIEnv * e = nullptr; bool mine = false;
    Env() { if (g_vm->GetEnv((void **) &e, JNI_VERSION_1_6) != JNI_OK) { mine = g_vm->AttachCurrentThread(&e, nullptr) == JNI_OK; if (!mine) e = nullptr; } }
    ~Env() { if (mine) g_vm->DetachCurrentThread(); }
};

extern "C" {
JNIEXPORT jint JNI_OnLoad(JavaVM * vm, void *) { g_vm = vm; return JNI_VERSION_1_6; }

// 返回空字符串 = 载好了
JNIEXPORT jbyteArray JNICALL Java_local_chat_app_Synth_load(JNIEnv * e, jclass, jbyteArray dir, jint threads) {
    std::string err;
    if (!g_core) {
        auto * c = new lcvoice::Core();
        if (c->load(str(e, dir), threads)) g_core = c;
        else { err = c->error.empty() ? "载入失败" : c->error; delete c; }
    }
    jbyteArray r = e->NewByteArray((jsize) err.size());
    e->SetByteArrayRegion(r, 0, (jsize) err.size(), (const jbyte *) err.data());
    return r;
}

JNIEXPORT jint JNICALL Java_local_chat_app_Synth_say(JNIEnv * e, jclass, jbyteArray text, jbyteArray lang, jbyteArray vpath, jbyteArray vtext, jbyteArray vlang, jobject sink) {
    if (!g_core) return -1;
    g_stop = false;
    jobject    s = e->NewGlobalRef(sink);
    jmethodID  m = e->GetMethodID(e->GetObjectClass(sink), "chunk", "([F)Z");
    const int  rc = g_core->say(str(e, text), str(e, lang), { str(e, vpath), str(e, vtext), str(e, vlang) }, [s, m](const float * x, int n) {
        Env v;
        if (!v.e) return false;
        jfloatArray a = v.e->NewFloatArray(n);
        if (!a) { v.e->ExceptionClear(); return false; }
        v.e->SetFloatArrayRegion(a, 0, n, x);
        const bool go = v.e->CallBooleanMethod(s, m, a);
        if (v.e->ExceptionCheck()) { v.e->ExceptionClear(); return false; }
        v.e->DeleteLocalRef(a);
        return go;
    }, g_stop);
    e->DeleteGlobalRef(s);
    return rc;
}

// 返回空字符串 = 做好了
JNIEXPORT jbyteArray JNICALL Java_local_chat_app_Synth_make(JNIEnv * e, jclass, jbyteArray encoder, jfloatArray pcm, jint rate, jbyteArray vpath, jbyteArray vtext, jbyteArray vlang) {
    std::string err = "语音程序没载好";
    if (g_core) {
        std::vector<float> x((size_t) e->GetArrayLength(pcm)); unsigned warn = 0;
        e->GetFloatArrayRegion(pcm, 0, (jsize) x.size(), x.data());
        err = g_core->make(str(e, encoder), x, rate, { str(e, vpath), str(e, vtext), str(e, vlang) }, warn) ? "" : g_core->error.empty() ? "做不出来" : g_core->error;
    }
    jbyteArray r = e->NewByteArray((jsize) err.size());
    e->SetByteArrayRegion(r, 0, (jsize) err.size(), (const jbyte *) err.data());
    return r;
}

JNIEXPORT void JNICALL Java_local_chat_app_Synth_stop(JNIEnv *, jclass) { g_stop = true; }
}
