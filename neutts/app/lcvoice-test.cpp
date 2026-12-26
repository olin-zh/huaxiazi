// lcvoice-test <数据目录> <输出目录> [线程数]  从标准输入读“语言<TAB>句子”，每句写一个 f32 文件
// 其中一行 make<TAB>录音.f32<TAB>采样率<TAB>语言<TAB>原文：做一个音色，后面的句子都用它；use<TAB>音色.mtv<TAB>语言<TAB>原文：换音色
#include "lcvoice.h"
#include <chrono>
#include <fstream>
#include <iostream>
int main(int n, char ** v) {
    using clk = std::chrono::steady_clock;
    const auto ms = [](clk::time_point t) { return std::chrono::duration<double, std::milli>(clk::now() - t).count(); };
    auto t0 = clk::now();
    lcvoice::Core c;
    if (!c.load(v[1], n > 3 ? atoi(v[3]) : 0)) { std::cerr << c.error << "\n"; return 1; }
    printf("载入 %.0f ms\n", ms(t0));
    std::string l; int i = 0; double all = 0, took = 0;
    lcvoice::Who who;
    while (std::getline(std::cin, l)) {
        if (l.rfind("make\t", 0) == 0 || l.rfind("use\t", 0) == 0) {
            std::vector<std::string> f; for (size_t a = 0, b; a != std::string::npos; a = b == std::string::npos ? b : b + 1) { b = l.find('\t', a); f.push_back(l.substr(a, b == std::string::npos ? b : b - a)); }
            if (f[0] == "use") { who = { f[1], f[3], f[2] }; continue; }
            std::ifstream in(f[1], std::ios::binary | std::ios::ate); std::vector<float> x((size_t) in.tellg() / 4); in.seekg(0); in.read((char *) x.data(), (std::streamsize) x.size() * 4);
            who = { std::string(v[2]) + "/made.mtv", f[4], f[3] }; unsigned w = 0; const auto t = clk::now();
            const bool ok = c.make(std::string(v[1]) + "/neutts-voice-encoder-q8_0.gguf", x, atoi(f[2].c_str()), who, w);
            printf("做音色 %s，用时 %.0f ms，提醒 %u %s\n", ok ? "成功" : "失败", ms(t), w, ok ? "" : c.error.c_str()); continue;
        }
        const size_t t = l.find('\t'); std::atomic<bool> stop{ false }; std::vector<float> a; double first = 0;
        const std::string lang = l.substr(0, t); const bool cut = lang == "stop";
        t0 = clk::now();
        const int rc = c.say(l.substr(t + 1), cut ? "zh" : lang, who, [&](const float * x, int k) { if (a.empty()) first = ms(t0); a.insert(a.end(), x, x + k); if (cut) stop = true; return true; }, stop);
        const double u = ms(t0); all += a.size() / 24.0; took += u;
        printf("%02d rc=%d 第一段 %.0f ms，%.1f 秒语音，用时 %.0f ms\t%s%s\n", i, rc, first, a.size() / 24000.0, u, l.c_str(), rc < 0 ? c.error.c_str() : ""); fflush(stdout);
        char f[32]; snprintf(f, sizeof f, "/%02d.f32", i++); std::ofstream o(std::string(v[2]) + f, std::ios::binary); o.write((const char *) a.data(), (std::streamsize) a.size() * 4);
    }
    printf("合计 %.1f 秒语音，%.3f 倍实时\n", all / 1000, took / all);
    std::ifstream s("/proc/self/status"); while (std::getline(s, l)) if (l.rfind("VmHWM", 0) == 0 || l.rfind("RssAnon", 0) == 0) puts(l.c_str());
}
