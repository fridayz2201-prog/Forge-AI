#include "llama_bridge.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#if defined(FORGE_HAS_LLAMA_CPP) && FORGE_HAS_LLAMA_CPP
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wdeprecated-declarations"
#include "llama.h"
#pragma GCC diagnostic pop
#endif


static void write_err(char* buf, int len, const char* msg) {
    if (!buf || len <= 0) return;
    std::snprintf(buf, static_cast<size_t>(len), "%s", msg ? msg : "Unknown error");
}

// Returns the length of the longest valid UTF-8 prefix of `s`.
// Prevents sending split multi-byte characters across JNI.
static size_t valid_utf8_prefix_len(const std::string& s) {
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        size_t need = 0;
        if (c < 0x80) {
            need = 1;
        } else if ((c & 0xE0) == 0xC0) {
            need = 2;
        } else if ((c & 0xF0) == 0xE0) {
            need = 3;
        } else if ((c & 0xF8) == 0xF0) {
            need = 4;
        } else {
            // Invalid leading byte; emit up to here so we don't stall.
            return i + 1;
        }
        if (i + need > n) {
            break;
        }
        i += need;
    }
    return i;
}

#if defined(FORGE_HAS_LLAMA_CPP) && FORGE_HAS_LLAMA_CPP

#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wdeprecated-declarations"

struct ForgeLlamaHandle {
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    int n_ctx = 1024;
    int n_threads = 2;
    std::vector<llama_token> last_tokens;
    std::vector<llama_token> scratch_tokens;
    std::string utf8_pending;
    std::string send_buf;
    bool supports_prefix_reuse = true;
    std::mutex busy_mutex;
};

extern "C" int forge_llama_is_available(void) {
    return 1;
}

extern "C" void forge_llama_backend_init(void) {
    llama_backend_init();
}

extern "C" void* forge_llama_load_model(
    const char* path,
    int n_ctx,
    int n_threads,
    int use_mmap,
    int use_mlock,
    int n_gpu_layers,
    char* err_buf,
    int err_buf_len
) {
    if (!path || std::strlen(path) == 0) {
        write_err(err_buf, err_buf_len, "Model path is empty");
        return nullptr;
    }

    llama_model_params mparams = llama_model_default_params();
    if (use_mmap != 0 && use_mlock != 0) {
        mparams.load_mode = LLAMA_LOAD_MODE_MMAP_MLOCK;
    } else if (use_mlock != 0) {
        mparams.load_mode = LLAMA_LOAD_MODE_MLOCK;
    } else if (use_mmap != 0) {
        mparams.load_mode = LLAMA_LOAD_MODE_MMAP;
    } else {
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;
    }
    mparams.n_gpu_layers = n_gpu_layers;

    llama_model* model = llama_model_load_from_file(path, mparams);
    if (!model) {
        write_err(err_buf, err_buf_len, "llama.cpp failed to load GGUF model (corrupt or unsupported arch)");
        return nullptr;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(n_ctx > 0 ? n_ctx : 1024);
    cparams.n_batch = 512;
    cparams.n_ubatch = 256;
    cparams.n_threads = n_threads > 0 ? n_threads : 2;
    // Separate compute-bound prefill threads from bandwidth-bound A76 decode threads
    cparams.n_threads_batch = std::max(cparams.n_threads, 4);
    // Use AUTO Flash Attention & default KV types (Qwen3.5 hybrid GDN aborts on forced FA + Q8_0 KV)
    cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;

    llama_context* ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        llama_model_free(model);
        write_err(err_buf, err_buf_len, "Failed to allocate llama.cpp context (insufficient RAM?)");
        return nullptr;
    }

    auto* handle = new ForgeLlamaHandle();
    handle->model = model;
    handle->ctx = ctx;
    handle->n_ctx = static_cast<int>(cparams.n_ctx);
    handle->n_threads = cparams.n_threads;

    handle->utf8_pending.reserve(256);
    handle->send_buf.reserve(256);

    // 1-token warm-up so OS pages and CPU caches are hot before the first message
    const llama_vocab* vocab = llama_model_get_vocab(model);
    if (vocab) {
        llama_token warm_tok = llama_vocab_bos(vocab);
        if (warm_tok < 0) warm_tok = 0;
        llama_batch warm_batch = llama_batch_get_one(&warm_tok, 1);
        llama_decode(ctx, warm_batch);
        llama_memory_clear(llama_get_memory(ctx), true);
    }

    return handle;
}

extern "C" void forge_llama_free_model(void* raw) {
    if (!raw) return;
    auto* handle = static_cast<ForgeLlamaHandle*>(raw);
    {
        std::lock_guard<std::mutex> guard(handle->busy_mutex);
        if (handle->ctx) {
        llama_free(handle->ctx);
        handle->ctx = nullptr;
    }
        if (handle->model) {
            llama_model_free(handle->model);
            handle->model = nullptr;
        }
    }
    delete handle;
}

extern "C" int forge_llama_generate(
    void* raw,
    const char* prompt,
    int max_tokens,
    float temperature,
    float top_p,
    float repeat_penalty,
    forge_token_cb callback,
    void* user_data,
    int* out_tokens,
    int64_t* out_ttft_ms,
    char* err_buf,
    int err_buf_len
) {
    if (!raw || !prompt) {
        write_err(err_buf, err_buf_len, "Invalid handle or prompt");
        return -1;
    }

    auto* handle = static_cast<ForgeLlamaHandle*>(raw);
    std::lock_guard<std::mutex> guard(handle->busy_mutex);
    const llama_vocab* vocab = llama_model_get_vocab(handle->model);
    if (!vocab) {
        write_err(err_buf, err_buf_len, "Model vocabulary unavailable");
        return -1;
    }

    const int prompt_len = static_cast<int>(std::strlen(prompt));
    auto& tokens = handle->scratch_tokens;
    const size_t min_cap = static_cast<size_t>(prompt_len) + 8;
    if (tokens.size() < min_cap) {
        tokens.resize(min_cap);
    }
    int n_prompt = llama_tokenize(vocab, prompt, prompt_len, tokens.data(), static_cast<int>(tokens.size()), true, true);
    if (n_prompt < 0) {
        tokens.resize(static_cast<size_t>(-n_prompt));
        n_prompt = llama_tokenize(vocab, prompt, prompt_len, tokens.data(), static_cast<int>(tokens.size()), true, true);
    }
    if (n_prompt <= 0) {
        write_err(err_buf, err_buf_len, "Failed to tokenize prompt");
        return -1;
    }
    tokens.resize(static_cast<size_t>(n_prompt));

    if (n_prompt >= handle->n_ctx) {
        write_err(err_buf, err_buf_len, "Prompt exceeds configured context length");
        return -1;
    }

    const auto t_start = std::chrono::steady_clock::now();
    bool first_token = true;
    int generated = 0;

    // KV-cache prefix reuse: skip re-evaluating shared chat history when supported.
    // On hybrid models (e.g. Qwen3.5 GDN), seq_rm returns false so we safely fall back.
    size_t common = 0;
    const size_t max_common = std::min(handle->last_tokens.size(), tokens.size());
    while (common < max_common && handle->last_tokens[common] == tokens[common]) {
        ++common;
    }
    if (common > 0 && common == tokens.size()) {
        --common; // Keep at least 1 token to produce logits
    }

    llama_memory_t mem = llama_get_memory(handle->ctx);
    bool reused = false;
    if (common > 0 && mem && handle->supports_prefix_reuse) {
        if (llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
            reused = true;
        } else {
            // Hybrid models (e.g. Qwen3.5 GDN) cannot edit partial KV prefixes; auto-disable shadow prefill.
            handle->supports_prefix_reuse = false;
        }
    }
    if (!reused) {
        if (mem) {
            llama_memory_clear(mem, true);
        }
        common = 0;
    }

    const int n_eval = n_prompt - static_cast<int>(common);
    const int batch_cap = 512;
    for (int offset = 0; offset < n_eval; offset += batch_cap) {
        const int chunk = std::min(batch_cap, n_eval - offset);
        llama_batch batch = llama_batch_get_one(tokens.data() + common + offset, chunk);
        if (llama_decode(handle->ctx, batch) != 0) {
            handle->last_tokens.clear();
            write_err(err_buf, err_buf_len, "Prompt decode failed");
            return -1;
        }
    }
    // Swap instead of copying the entire prompt token vector.
    // Reserve space for generated tokens so push_back never reallocates in the hot loop.
    std::swap(handle->last_tokens, tokens);
    const size_t max_expected = static_cast<size_t>(std::min(handle->n_ctx, n_prompt + std::max(0, max_tokens)));
    if (handle->last_tokens.capacity() < max_expected) {
        handle->last_tokens.reserve(max_expected);
    }

    llama_sampler* smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(
        smpl,
        llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0.0f, 0.0f)
    );
    if (temperature <= 0.01f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    int result_code = 0;
    char piece_buf[256];
    std::string& utf8_pending = handle->utf8_pending;
    std::string& send_buf = handle->send_buf;
    utf8_pending.clear();
    send_buf.clear();

    // First token is flushed immediately for lowest TTFT; subsequent tokens are
    // batched (~40ms or >=32 bytes) to cut cross-language JNI callback overhead.
    auto last_flush = t_start;
    constexpr int64_t kBatchIntervalMs = 40;
    constexpr size_t kBatchByteThreshold = 32;

    auto flush_utf8 = [&](bool force) -> int {
        if (utf8_pending.empty() || !callback) return 0;
        const size_t ready = valid_utf8_prefix_len(utf8_pending);
        const size_t n_send = force ? utf8_pending.size() : ready;
        if (n_send == 0) return 0;

        send_buf.assign(utf8_pending.data(), n_send);
        utf8_pending.erase(0, n_send);
        if (first_token) {
            const auto t_first = std::chrono::steady_clock::now();
            if (out_ttft_ms) {
                *out_ttft_ms = std::chrono::duration_cast<std::chrono::milliseconds>(t_first - t_start).count();
            }
            first_token = false;
            last_flush = t_first;
        } else {
            last_flush = std::chrono::steady_clock::now();
        }
        return callback(send_buf.c_str(), user_data);
    };

    for (int i = 0; i < max_tokens && (n_prompt + i) < handle->n_ctx; ++i) {
        llama_token next_tok = llama_sampler_sample(smpl, handle->ctx, -1);
        llama_sampler_accept(smpl, next_tok);

        if (llama_vocab_is_eog(vocab, next_tok)) {
            break;
        }

        int n_piece = llama_token_to_piece(vocab, next_tok, piece_buf, sizeof(piece_buf) - 1, 0, true);
        if (n_piece > 0) {
            utf8_pending.append(piece_buf, static_cast<size_t>(n_piece));
            const auto now = std::chrono::steady_clock::now();
            const int64_t since_ms = std::chrono::duration_cast<std::chrono::milliseconds>(now - last_flush).count();
            if (first_token || utf8_pending.size() >= kBatchByteThreshold || since_ms >= kBatchIntervalMs) {
                if (flush_utf8(false) != 0) {
                    result_code = 1; // Cancelled
                    break;
                }
            }
        }

        ++generated;
        handle->last_tokens.push_back(next_tok);
        llama_batch next_batch = llama_batch_get_one(&next_tok, 1);
        if (llama_decode(handle->ctx, next_batch) != 0) {
            write_err(err_buf, err_buf_len, "Token decode failed");
            result_code = -1;
            break;
        }
    }

    if (result_code == 0 && !utf8_pending.empty()) {
        flush_utf8(true);
    }

    llama_sampler_free(smpl);
    if (out_tokens) *out_tokens = generated;
    if (first_token && out_ttft_ms) *out_ttft_ms = 0;
    return result_code;
}


extern "C" int forge_llama_prefill(void* raw, const char* prompt) {
    if (!raw || !prompt || std::strlen(prompt) == 0) return 0;
    auto* handle = static_cast<ForgeLlamaHandle*>(raw);
    if (!handle->supports_prefix_reuse) return 1;
    std::unique_lock<std::mutex> lock(handle->busy_mutex, std::try_to_lock);
    if (!lock.owns_lock()) return 0;

    const llama_vocab* vocab = llama_model_get_vocab(handle->model);
    if (!vocab) return -1;

    const int prompt_len = static_cast<int>(std::strlen(prompt));
    auto& tokens = handle->scratch_tokens;
    const size_t min_cap = static_cast<size_t>(prompt_len) + 8;
    if (tokens.size() < min_cap) {
        tokens.resize(min_cap);
    }
    int n_prompt = llama_tokenize(vocab, prompt, prompt_len, tokens.data(), static_cast<int>(tokens.size()), true, true);
    if (n_prompt < 0) {
        tokens.resize(static_cast<size_t>(-n_prompt));
        n_prompt = llama_tokenize(vocab, prompt, prompt_len, tokens.data(), static_cast<int>(tokens.size()), true, true);
    }
    if (n_prompt <= 0 || n_prompt >= handle->n_ctx) return 0;
    tokens.resize(static_cast<size_t>(n_prompt));

    size_t common = 0;
    const size_t max_common = std::min(handle->last_tokens.size(), tokens.size());
    while (common < max_common && handle->last_tokens[common] == tokens[common]) {
        ++common;
    }
    if (common == tokens.size()) return 0; // Already prefilled

    llama_memory_t mem = llama_get_memory(handle->ctx);
    if (common > 0 && mem) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
            handle->supports_prefix_reuse = false;
            return 1;
        }
    } else if (common == 0 && mem) {
        llama_memory_clear(mem, true);
    }

    const int n_eval = n_prompt - static_cast<int>(common);
    const int batch_cap = 512;
    for (int offset = 0; offset < n_eval; offset += batch_cap) {
        const int chunk = std::min(batch_cap, n_eval - offset);
        llama_batch batch = llama_batch_get_one(tokens.data() + common + offset, chunk);
        if (llama_decode(handle->ctx, batch) != 0) {
            handle->last_tokens.clear();
            return -1;
        }
    }
    std::swap(handle->last_tokens, tokens);
    return 0;
}

#pragma GCC diagnostic pop

#else

extern "C" int forge_llama_is_available(void) {
    return 0;
}

extern "C" int forge_llama_prefill(void* handle, const char* prompt) {
    (void)handle; (void)prompt; return 1;
}

extern "C" void forge_llama_backend_init(void) {}

extern "C" void* forge_llama_load_model(
    const char*, int, int, int, int, int,
    char* err_buf, int err_buf_len
) {
    write_err(err_buf, err_buf_len, "llama.cpp is not linked. Clone llama.cpp into third_party/llama.cpp and rebuild.");
    return nullptr;
}

extern "C" void forge_llama_free_model(void*) {}

extern "C" int forge_llama_generate(
    void*, const char*, int, float, float, float,
    forge_token_cb, void*, int* out_tokens, int64_t* out_ttft_ms,
    char* err_buf, int err_buf_len
) {
    if (out_tokens) *out_tokens = 0;
    if (out_ttft_ms) *out_ttft_ms = 0;
    write_err(err_buf, err_buf_len, "llama.cpp inference backend is not linked in this build.");
    return -1;
}

#endif
