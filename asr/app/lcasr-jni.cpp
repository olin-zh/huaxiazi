// 给 local.chat.app.Ear 用的接口层
#include "lcasr.h"
#include <jni.h>
static lcasr::Core * g_core = nullptr;
static std::string str(JNIEnv * e, jbyteArray a) { std::string s((size_t) e->GetArrayLength(a), 0); e->GetByteArrayRegion(a, 0, (jsize) s.size(), (jbyte *) &s[0]); return s; }
static jbyteArray bytes(JNIEnv * e, const std::string & s) { jbyteArray r = e->NewByteArray((jsize) s.size()); e->SetByteArrayRegion(r, 0, (jsize) s.size(), (const jbyte *) s.data()); return r; }
extern "C" {
// 返回空字符串 = 载好了
JNIEXPORT jbyteArray JNICALL Java_local_chat_app_Ear_load(JNIEnv * e, jclass, jbyteArray text, jbyteArray audio, jint threads) {
    if (g_core) return bytes(e, "");
    auto * c = new lcasr::Core();
    if (c->load(str(e, text), str(e, audio), threads)) { g_core = c; return bytes(e, ""); }
    std::string err = c->error; delete c; return bytes(e, err);
}
// 返回 null = 出错或停不下来，结果不能用
JNIEXPORT jbyteArray JNICALL Java_local_chat_app_Ear_run(JNIEnv * e, jclass, jshortArray pcm, jbyteArray lang) {
    if (!g_core) return nullptr;
    std::vector<jshort> s((size_t) e->GetArrayLength(pcm)); e->GetShortArrayRegion(pcm, 0, (jsize) s.size(), s.data());
    std::vector<float> x(s.size()); for (size_t i = 0; i < s.size(); i++) x[i] = s[i] / 32768.f;
    std::string out;
    return g_core->run(x.data(), x.size(), str(e, lang), out) == 0 ? bytes(e, out) : nullptr;
}
}
