// lcasr-test 文字部分.gguf 听音部分.gguf 线程数 语言(-=自动) a.wav ...   （wav 要 16k 单声道 16 位）
#include "lcasr.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <cstring>
int main(int c, char ** v) {
    auto now = [] { return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count(); };
    if (c < 6) return 1;
    lcasr::Core k; double t = now();
    if (!k.load(v[1], v[2], atoi(v[3]))) { fprintf(stderr, "%s\n", k.error.c_str()); return 1; }
    fprintf(stderr, "载入 %.0f 毫秒\n", now() - t);
    for (int i = 5; i < c; i++) {
        std::ifstream f(v[i], std::ios::binary); std::vector<char> b((std::istreambuf_iterator<char>(f)), {});
        size_t at = 12; while (at + 8 < b.size() && memcmp(&b[at], "data", 4)) { uint32_t n; memcpy(&n, &b[at + 4], 4); at += 8 + n; } at += 8;
        std::vector<float> x((b.size() - at) / 2); for (size_t j = 0; j < x.size(); j++) { int16_t s; memcpy(&s, &b[at + 2 * j], 2); x[j] = s / 32768.f; }
        std::string o; t = now(); int rc = k.run(x.data(), x.size(), strcmp(v[4], "-") ? v[4] : "", o);
        const char * n = strrchr(v[i], '/'); printf("%s\t%s\t%.0f\t%d\n", n ? n + 1 : v[i], o.c_str(), now() - t, rc); fflush(stdout);
    }
}
