#ifndef FORGE_LLAMA_BRIDGE_H
#define FORGE_LLAMA_BRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Return 1 to stop generation early, 0 to continue.
typedef int (*forge_token_cb)(const char* token_utf8, void* user_data);

int forge_llama_is_available(void);
void forge_llama_backend_init(void);

void* forge_llama_load_model(
    const char* path,
    int n_ctx,
    int n_threads,
    int use_mmap,
    int use_mlock,
    int n_gpu_layers,
    char* err_buf,
    int err_buf_len
);

void forge_llama_free_model(void* handle);

// Returns: 0 = completed, 1 = cancelled by callback, < 0 = error
int forge_llama_generate(
    void* handle,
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
);

// Optional background KV-cache prefill while user pauses typing.
// Returns: 0 = prefilled/skipped, 1 = unsupported (hybrid model), < 0 = error
int forge_llama_prefill(void* handle, const char* prompt);

#ifdef __cplusplus
}
#endif

#endif // FORGE_LLAMA_BRIDGE_H
