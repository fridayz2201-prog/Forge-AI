//! Safe Rust wrapper around the `llama_bridge.cpp` C ABI (`libllama_bridge.so`).
//! Provides reliable CPU NEON inference and explicit backend-unavailable reporting
//! when `third_party/llama.cpp` was not linked during the build.

use crate::error::{ForgeError, ForgeResult};
use crate::runtime::engine::{GenerationOutput, GenerationParams, InferenceEngine, LoadConfig};
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_float, c_int, c_void};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Instant;

#[cfg(target_os = "android")]
extern "C" {
    fn forge_llama_is_available() -> c_int;
    fn forge_llama_backend_init();
    fn forge_llama_load_model(
        path: *const c_char,
        n_ctx: c_int,
        n_threads: c_int,
        use_mmap: c_int,
        use_mlock: c_int,
        n_gpu_layers: c_int,
        err_buf: *mut c_char,
        err_buf_len: c_int,
    ) -> *mut c_void;
    fn forge_llama_free_model(handle: *mut c_void);
    fn forge_llama_generate(
        handle: *mut c_void,
        prompt: *const c_char,
        max_tokens: c_int,
        temperature: c_float,
        top_p: c_float,
        repeat_penalty: c_float,
        callback: extern "C" fn(token_utf8: *const c_char, user_data: *mut c_void) -> c_int,
        user_data: *mut c_void,
        out_tokens: *mut c_int,
        out_ttft_ms: *mut i64,
        err_buf: *mut c_char,
        err_buf_len: c_int,
    ) -> c_int;
}

struct StreamState<'a> {
    cancel_flag: &'a AtomicBool,
    on_token: &'a mut dyn FnMut(&str),
    collected: String,
    first_token_seen: bool,
}

#[cfg(target_os = "android")]
extern "C" fn rust_token_cb(token_utf8: *const c_char, user_data: *mut c_void) -> c_int {
    if user_data.is_null() {
        return 1; // Stop
    }
    let state = unsafe { &mut *(user_data as *mut StreamState<'_>) };
    if state.cancel_flag.load(Ordering::Relaxed) {
        return 1; // Signal C bridge to stop decoding
    }
    if !token_utf8.is_null() {
        let piece = unsafe { CStr::from_ptr(token_utf8).to_string_lossy() };
        state.first_token_seen = true;
        state.collected.push_str(&piece);
        (state.on_token)(&piece);
    }
    0 // Continue
}

pub struct LlamaCppEngine {
    #[cfg(target_os = "android")]
    handle: *mut c_void,
    loaded: bool,
}

unsafe impl Send for LlamaCppEngine {}
unsafe impl Sync for LlamaCppEngine {}

impl Default for LlamaCppEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl LlamaCppEngine {
    pub fn new() -> Self {
        #[cfg(target_os = "android")]
        unsafe {
            forge_llama_backend_init();
        }
        Self {
            #[cfg(target_os = "android")]
            handle: std::ptr::null_mut(),
            loaded: false,
        }
    }
}

impl Drop for LlamaCppEngine {
    fn drop(&mut self) {
        self.unload_model();
    }
}

impl InferenceEngine for LlamaCppEngine {
    fn backend_name(&self) -> &str {
        "llama.cpp (CPU NEON)"
    }

    fn is_backend_available(&self) -> bool {
        #[cfg(target_os = "android")]
        {
            unsafe { forge_llama_is_available() != 0 }
        }
        #[cfg(not(target_os = "android"))]
        {
            false
        }
    }

    fn load_model(&mut self, model_path: &Path, cfg: &LoadConfig) -> ForgeResult<()> {
        self.unload_model();

        #[cfg(target_os = "android")]
        {
            if !self.is_backend_available() {
                return Err(ForgeError::BackendUnavailable(
                    "llama.cpp native backend is not linked in this build. Clone llama.cpp into third_party/llama.cpp and rebuild.".to_string(),
                ));
            }
            let c_path = CString::new(model_path.to_string_lossy().as_bytes())
                .map_err(|_| ForgeError::InvalidInput("Invalid model path".to_string()))?;
            let mut err_buf = vec![0u8; 512];
            let ptr = unsafe {
                forge_llama_load_model(
                    c_path.as_ptr(),
                    cfg.context_length as c_int,
                    cfg.threads as c_int,
                    if cfg.use_mmap { 1 } else { 0 },
                    if cfg.use_mlock { 1 } else { 0 },
                    cfg.gpu_layers as c_int,
                    err_buf.as_mut_ptr() as *mut c_char,
                    err_buf.len() as c_int,
                )
            };
            if ptr.is_null() {
                let err_msg = unsafe {
                    CStr::from_ptr(err_buf.as_ptr() as *const c_char)
                        .to_string_lossy()
                        .to_string()
                };
                return Err(ForgeError::Runtime(if err_msg.is_empty() {
                    "Failed to load GGUF model".to_string()
                } else {
                    err_msg
                }));
            }
            self.handle = ptr;
            self.loaded = true;
            Ok(())
        }

        #[cfg(not(target_os = "android"))]
        {
            let _ = (model_path, cfg);
            Err(ForgeError::BackendUnavailable(
                "llama.cpp Android bridge is only linked on target_os = \"android\"".to_string(),
            ))
        }
    }

    fn unload_model(&mut self) {
        #[cfg(target_os = "android")]
        {
            if !self.handle.is_null() {
                unsafe { forge_llama_free_model(self.handle) };
                self.handle = std::ptr::null_mut();
            }
        }
        self.loaded = false;
    }

    fn is_loaded(&self) -> bool {
        self.loaded
    }

    fn generate_streaming(
        &mut self,
        params: &GenerationParams,
        cancel_flag: &AtomicBool,
        on_token: &mut dyn FnMut(&str),
    ) -> ForgeResult<GenerationOutput> {
        if !self.loaded {
            return Err(ForgeError::Runtime("No model is currently loaded".to_string()));
        }

        #[cfg(target_os = "android")]
        {
            let started = Instant::now();
            let c_prompt = CString::new(params.prompt.as_bytes())
                .map_err(|_| ForgeError::InvalidInput("Prompt contains null byte".to_string()))?;
            let mut state = StreamState {
                cancel_flag,
                on_token,
                collected: String::new(),
                first_token_seen: false,
            };
            let mut out_tokens: c_int = 0;
            let mut out_ttft_ms: i64 = 0;
            let mut err_buf = vec![0u8; 512];

            let rc = unsafe {
                forge_llama_generate(
                    self.handle,
                    c_prompt.as_ptr(),
                    params.max_tokens as c_int,
                    params.temperature as c_float,
                    params.top_p as c_float,
                    params.repeat_penalty as c_float,
                    rust_token_cb,
                    &mut state as *mut StreamState<'_> as *mut c_void,
                    &mut out_tokens,
                    &mut out_ttft_ms,
                    err_buf.as_mut_ptr() as *mut c_char,
                    err_buf.len() as c_int,
                )
            };

            if rc < 0 {
                let err_msg = unsafe {
                    CStr::from_ptr(err_buf.as_ptr() as *const c_char)
                        .to_string_lossy()
                        .to_string()
                };
                return Err(ForgeError::Runtime(if err_msg.is_empty() {
                    "Generation failed".to_string()
                } else {
                    err_msg
                }));
            }

            let cancelled = cancel_flag.load(Ordering::Relaxed) || rc == 1;
            let total_duration_ms = started.elapsed().as_millis() as u64;
            Ok(GenerationOutput {
                text: state.collected,
                tokens_generated: out_tokens.max(0) as u32,
                ttft_ms: out_ttft_ms.max(0) as u64,
                total_duration_ms,
                cancelled,
            })
        }

        #[cfg(not(target_os = "android"))]
        {
            let _ = (params, cancel_flag, on_token);
            Err(ForgeError::BackendUnavailable(
                "Native llama.cpp inference requires Android build".to_string(),
            ))
        }
    }
}
