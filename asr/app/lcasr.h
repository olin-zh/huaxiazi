// 语音识别：Cohere Transcribe 2.0 Nano，一段声音进、一段文字出
#pragma once
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"
#include <algorithm>
#include <memory>
#include <string>
#include <vector>

namespace lcasr {
struct Core {
    llama_model *   model = nullptr;
    llama_context * ctx   = nullptr;
    mtmd_context *  aud   = nullptr;
    std::string     error;

    ~Core() { if (aud) mtmd_free(aud); if (ctx) llama_free(ctx); if (model) llama_model_free(model); }

    bool load(const std::string & text, const std::string & audio, int threads) {
        auto quiet = [](ggml_log_level, const char *, void *) {};
        llama_log_set(quiet, nullptr); mtmd_helper_log_set(quiet, nullptr);
        llama_backend_init();
        auto mp = llama_model_default_params(); mp.n_gpu_layers = 0;
        model = llama_model_load_from_file(text.c_str(), mp);
        if (!model) { error = "识别模型载入失败"; return false; }
        auto cp = llama_context_default_params();
        cp.n_ctx = 1024; cp.n_batch = cp.n_ubatch = 1024; cp.n_threads = cp.n_threads_batch = threads; cp.no_perf = true;
        ctx = llama_init_from_model(model, cp);
        if (!ctx) { error = "识别模型载入失败"; return false; }
        auto ap = mtmd_context_params_default(); ap.use_gpu = false; ap.print_timings = false; ap.n_threads = threads; ap.warmup = true;
        aud = mtmd_init_from_file(audio.c_str(), model, ap);
        if (!aud || !mtmd_support_audio(aud)) { error = "识别模型载入失败"; return false; }
        return true;
    }

    // 同一小段连着出现五次以上：声音太差时会这样停不下来
    static bool looping(const std::vector<llama_token> & t) {
        for (size_t k = 1; k <= 12; k++) {
            if (t.size() < k * 5) break;
            bool same = true;
            for (size_t i = t.size() - k * 4; same && i < t.size(); i++) same = t[i] == t[i - k];
            if (same) return true;
        }
        return false;
    }

    // 16 kHz 单声道。返回 0 = 好了；1 = 停不下来，结果不能用；-1 = 出错
    int run(const float * pcm, size_t n, const std::string & lang, std::string & out) {
        out.clear();
        std::unique_ptr<mtmd_bitmap, void (*)(mtmd_bitmap *)> bm(mtmd_bitmap_init_from_audio(n, pcm), mtmd_bitmap_free);
        std::unique_ptr<mtmd_input_chunks, void (*)(mtmd_input_chunks *)> ch(mtmd_input_chunks_init(), mtmd_input_chunks_free);
        const std::string p = std::string(mtmd_get_marker(aud)) + "<|startofcontext|><|startoftranscript|><|pnc|><|verbatim|><|" + (lang.empty() ? "unklang" : lang) + "|>";
        mtmd_input_text t{ p.c_str(), p.size(), true, true };
        const mtmd_bitmap * b = bm.get();
        if (mtmd_tokenize(aud, ch.get(), &t, &b, 1) != 0) return -1;
        // 长声音会被切成几段，每段单独听写再接起来
        std::vector<const mtmd_input_chunk *> media, text;
        for (size_t i = 0; i < mtmd_input_chunks_size(ch.get()); i++) {
            auto * c = mtmd_input_chunks_get(ch.get(), i);
            (mtmd_input_chunk_get_type(c) == MTMD_INPUT_CHUNK_TYPE_TEXT ? text : media).push_back(c);
        }
        const llama_vocab * v = llama_model_get_vocab(model);
        const int cap = 24 + (int) (std::min<size_t>(n, 35 * 16000) / 16000 * 14);
        for (auto * m : media) {
            llama_memory_clear(llama_get_memory(ctx), true);
            llama_pos past = 0;
            if (mtmd_helper_eval_chunk_single(aud, ctx, m, past, 0, 1024, false, &past) != 0) return -1;
            for (auto * c : text) if (mtmd_helper_eval_chunk_single(aud, ctx, c, past, 0, 1024, true, &past) != 0) return -1;
            std::vector<llama_token> got;
            std::string part;
            for (;;) {
                const float * l = llama_get_logits_ith(ctx, -1);
                llama_token k = (llama_token) (std::max_element(l, l + llama_vocab_n_tokens(v)) - l);
                if (llama_vocab_is_eog(v, k)) break;
                got.push_back(k);
                if ((int) got.size() >= cap || looping(got)) return 1;
                char buf[256];
                int w = llama_token_to_piece(v, k, buf, sizeof buf, 0, false);
                if (w > 0) part.append(buf, w);
                llama_batch one = llama_batch_get_one(&k, 1);
                if (llama_decode(ctx, one) != 0) return -1;
            }
            out += part;
        }
        const size_t s = out.find_first_not_of(" \t\r\n");
        out = s == std::string::npos ? "" : out.substr(s, out.find_last_not_of(" \t\r\n") - s + 1);
        return 0;
    }
};
}
