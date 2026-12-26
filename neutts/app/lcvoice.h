#pragma once
// 话匣子的语音核心：载入 NeuTTS 和音色，边生成边交出 24 kHz 单声道声音（已柔化、稳住音量）。
#include "neutts.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <functional>
#include <map>
#include <string>
#include <vector>

namespace lcvoice {

struct Biquad {
    double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, x1 = 0, x2 = 0, y1 = 0, y2 = 0;
    void set(double B0, double B1, double B2, double A0, double A1, double A2) { b0 = B0 / A0; b1 = B1 / A0; b2 = B2 / A0; a1 = A1 / A0; a2 = A2 / A0; }
    float run(float x) { const double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2; x2 = x1; x1 = x; y2 = y1; y1 = y; return (float) y; }
};

// 让声音柔一点：去掉低频噪声，压一点 3.2 kHz 附近和高频（用户选定样音时用的就是这组参数）
struct Soften {
    Biquad hp, eq, hs;
    Soften() {
        const double fs = 24000;
        { const double w = 2 * M_PI * 80 / fs, c = cos(w), a = sin(w) / (2 * 0.7071); hp.set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a); }
        { const double w = 2 * M_PI * 3200 / fs, c = cos(w), a = sin(w) / (2 * 0.8), A = pow(10, -3.0 / 40); eq.set(1 + a * A, -2 * c, 1 - a * A, 1 + a / A, -2 * c, 1 - a / A); }
        { const double w = 2 * M_PI * 6500 / fs, c = cos(w), a = sin(w) / (2 * 0.7071), A = pow(10, -3.0 / 40), s = 2 * sqrt(A) * a;
          hs.set(A * ((A + 1) + (A - 1) * c + s), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - s), (A + 1) - (A - 1) * c + s, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - s); }
    }
    float run(float x) { return hs.run(eq.run(hp.run(x))); }
};

// 稳住音量：每句是分开合成的，原本最多差 10 dB。一块一块地处理（一块约 0.6 秒，在块内可以往后看），
// 按说话部分的响度慢慢调到同一水平，再轻轻收一收句内的忽高忽低；停顿处不放大。
struct Leveler {
    static constexpr int    HOP = 480;          // 20 毫秒
    static constexpr double TARGET = -19, MEMORY = 1.0, START = 0.2, USUAL = -21, SQUEEZE = 0.35;
    Biquad kw;                                  // 人耳对高一点的声音更敏感，量响度时补上
    double e = START * pow(10, USUAL / 10), w = START, top = -60, gain = 0, fast = 0, near = 0;
    bool   begun = false, heard = false;
    Leveler() {
        const double o = 2 * M_PI * 1500 / 24000, c = cos(o), A = pow(10, 4.0 / 40), s = 2 * sqrt(A) * sin(o) / (2 * 0.7071);
        kw.set(A * ((A + 1) + (A - 1) * c + s), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - s), (A + 1) - (A - 1) * c + s, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - s);
    }
    static double clamp(double v, double a, double b) { return v < a ? a : v > b ? b : v; }
    void run(std::vector<float> & x) {
        const int n = (int) x.size(), hops = (n + HOP - 1) / HOP;
        std::vector<double> db((size_t) hops); std::vector<char> on((size_t) hops);
        for (int h = 0; h < hops; h++) {
            double p = 0; const int a = h * HOP, b = std::min(n, a + HOP);
            for (int i = a; i < b; i++) { const double v = kw.run(x[(size_t) i]); p += v * v; }
            p = p / (b - a) + 1e-12; const double d = db[(size_t) h] = 10 * log10(p);
            top = std::max(top - 0.06, d);
            on[(size_t) h] = d > -48 && d > top - 22;
            if (on[(size_t) h]) { const double q = exp(-0.02 / MEMORY); e = e * q + p * 0.02; w = w * q + 0.02; }
        }
        const double from = gain, mean = 10 * log10(e / w);
        gain = clamp(TARGET - mean, -12, 10);
        const double start = begun ? from : gain; begun = true;
        double prev = fast + start;
        for (int h = 0; h < hops; h++) {
            if (on[(size_t) h]) { near = heard ? near + 0.12 * (db[(size_t) h] - mean - near) : 0; heard = true; }
            fast += 0.2 * (clamp(-SQUEEZE * near, -4, 3) - fast);
            double r = std::min(1.0, 1.6 * (h + 1) / hops); r = r * r * (3 - 2 * r);
            const double next = start + (gain - start) * r + fast;
            const int a = h * HOP, b = std::min(n, a + HOP);
            for (int i = a; i < b; i++) {
                const double g = prev + (next - prev) * (i - a) / HOP; double v = x[(size_t) i] * pow(10, g / 20); const double m = fabs(v);
                if (m > 0.7) v = std::copysign(0.7 + 0.28 * tanh((m - 0.7) / 0.28), v);  // 太响的尖峰压圆，不破音
                x[(size_t) i] = (float) v;
            }
            prev = next;
        }
    }
};

using Sink = std::function<bool(const float *, int)>;  // 返回 false = 停下

// 一个音色：.mtv 文件、当时那段录音的原文和语言
struct Who { std::string path, text, lang; };

class Core {
  public:
    std::string error;

    ~Core() {
        for (auto & v : voice) neutts_voice_close(v.second);
        if (m) neutts_model_close(m);
    }

    // dir 里有两个 gguf、data/（文字处理）和 japanese/（日语词典）
    bool load(const std::string & dir, int threads) {
        setenv("NEUTTS_TELEMETRY", "0", 1);
        neutts_options o = neutts_options_default();
        const std::string data = dir + "/data";
        o.n_threads = threads; o.data_dir = data.c_str(); o.neural_engine = NEUTTS_NEURAL_ENGINE_OFF; o.telemetry = 0;
        if (neutts_model_open((dir + "/neutts-backbone-q8_0.gguf").c_str(), (dir + "/neutts-decoder-q8_0.gguf").c_str(), &o, &m) != NEUTTS_OK) return fail();
        for (const char * l : { "zh", "ja" }) if (!neutts_supports_language(m, l)) { error = "文字处理数据不全"; return false; }
        return true;
    }

    // 0 成功，1 被停掉，-1 出错。lang：zh / ja / en
    int say(const std::string & text, const std::string & lang, const Who & who, const Sink & sink, const std::atomic<bool> & stop) {
        neutts_voice *& v = voice[who.path];  // 用过的音色留着，下次马上能用
        if (!v && neutts_voice_open(m, who.path.c_str(), who.text.c_str(), who.lang.c_str(), &v) != NEUTTS_OK) { fail(); voice.erase(who.path); return -1; }
        const bool raw = getenv("LC_RAW") != nullptr;  // 对比用：不稳音量
        struct Ctx {
            const Sink & sink; const std::atomic<bool> & stop; const bool raw; Soften fx; Leveler lv; std::vector<float> o;
            bool flush() { if (o.empty()) return true; if (!raw) lv.run(o); const bool go = sink(o.data(), (int) o.size()); o.clear(); return go; }
        } c{ sink, stop, raw, {}, {}, {} };
        const neutts_status rc = neutts_synthesize_stream(m, v, text.c_str(), lang.c_str(), 5,
            [](const float * x, size_t n, void * u) -> int {
                Ctx & c = *(Ctx *) u;
                if (c.stop.load()) return 0;
                for (size_t i = 0; i < n; i++) c.o.push_back(c.fx.run(x[i]));
                return c.o.size() < CHUNK || c.flush();  // 每次交来的很碎，攒够一块再稳音量
            }, &c, nullptr);
        if (stop.load()) return 1;
        if (rc != NEUTTS_OK) { fail(); return -1; }
        return c.flush() ? 0 : 1;
    }

    // 用一段录音做音色，写到 who.path；who.text 是录音里说的话
    bool make(const std::string & encoder, const std::vector<float> & pcm, int rate, const Who & who, unsigned & warn) {
        return neutts_voice_create_ex(m, encoder.c_str(), pcm.data(), pcm.size(), rate, who.text.c_str(), who.lang.c_str(), who.path.c_str(), &warn) == NEUTTS_OK || fail();
    }

  private:
    static constexpr size_t CHUNK = 24000 * 64 / 100;
    neutts_model * m = nullptr;
    std::map<std::string, neutts_voice *> voice;
    bool fail() { error = neutts_last_error(); return false; }
};

}  // namespace lcvoice
