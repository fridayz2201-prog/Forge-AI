//! Safe Rust wrapper around the `llama_bridge.cpp` C ABI (`libllama_bridge.so`).
//! Dynamically loads `libllama_bridge.so` via `dlopen`/`dlsym` to avoid Android
//! bionic linker namespace issues.

use crate::error::{ForgeError, ForgeResult};
use crate::runtime::engine::{GenerationOutput, GenerationParams, InferenceEngine, LoadConfig};
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_float, c_int, c_void};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Instant;

#[cfg(target_os = "android")]
mod dyn_bridge {
    use once_cell::sync::OnceCell;
    use std::ffi::CString;
    use std::os::raw::{c_char, c_float, c_int, c_void};

    const RTLD_NOW: c_int = 2;

    extern "C" {
        fn dlopen(filename: *const c_char, flags: c_int) -> *mut c_void;
        fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
    }

    pub type TokenCb = extern "C" fn(token_utf8: *const c_char, user_data: *mut c_void) -> c_int;

    pub struct BridgeFns {
        pub is_available: unsafe extern "C" fn() -> c_int,
        pub backend_init: unsafe extern "C" fn(),
        pub load_model: unsafe extern "C" fn(
            path: *const c_char,
            n_ctx: c_int,
            n_threads: c_int,
            use_mmap: c_int,
            use_mlock: c_int,
            n_gpu_layers: c_int,
            err_buf: *mut c_char,
            err_buf_len: c_int,
        ) -> *mut c_void,
        pub free_model: unsafe extern "C" fn(handle: *mut c_void),
        pub generate: unsafe extern "C" fn(
            handle: *mut c_void,
            prompt: *const c_char,
            max_tokens: c_int,
            temperature: c_float,
            top_p: c_float,
            repeat_penalty: c_float,
            callback: TokenCb,
            user_data: *mut c_void,
            out_tokens: *mut c_int,
            out_ttft_ms: *mut i64,
            err_buf: *mut c_char,
            err_buf_len: c_int,
        ) -> c_int,
        pub prefill: Option<unsafe extern "C" fn(handle: *mut c_void, prompt: *const c_char) -> c_int>,
    }

    unsafe impl Send for BridgeFns {}
    unsafe impl Sync for BridgeFns {}

    static BRIDGE: OnceCell<Option<BridgeFns>> = OnceCell::new();

    unsafe fn sym<T>(lib: *mut c_void, name: &str) -> Option<T> {
        let cname = CString::new(name).ok()?;
        let ptr = dlsym(lib, cname.as_ptr());
        if ptr.is_null() {
            None
        } else {
            Some(std::mem::transmute_copy::<*mut c_void, T>(&ptr))
        }
    }

    pub fn get() -> Option<&'static BridgeFns> {
        BRIDGE
            .get_or_init(|| unsafe {
                let lib_name = CString::new("libllama_bridge.so").ok()?;
                let lib = dlopen(lib_name.as_ptr(), RTLD_NOW);
                if lib.is_null() {
                    return None;
                }
                Some(BridgeFns {
                    is_available: sym(lib, "forge_llama_is_available")?,
                    backend_init: sym(lib, "forge_llama_backend_init")?,
                    load_model: sym(lib, "forge_llama_load_model")?,
                    free_model: sym(lib, "forge_llama_free_model")?,
                    generate: sym(lib, "forge_llama_generate")?,
                    prefill: sym(lib, "forge_llama_prefill"),
                })
            })
            .as_ref()
    }
}

struct StreamState<'a> {
    cancel_flag: &'a AtomicBool,
    on_token: &'a mut dyn FnMut(&str),
    collected: String,
}

#[cfg(target_os = "android")]
extern "C" fn rust_token_cb(token_utf8: *const c_char, user_data: *mut c_void) -> c_int {
    if user_data.is_null() {
        return 1;
    }
    let state = unsafe { &mut *(user_data as *mut StreamState<'_>) };
    if state.cancel_flag.load(Ordering::Relaxed) {
        return 1;
    }
    if !token_utf8.is_null() {
        let piece = unsafe { CStr::from_ptr(token_utf8).to_string_lossy() };
        state.collected.push_str(&piece);
        (state.on_token)(&piece);
    }
    0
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
        if let Some(fns) = dyn_bridge::get() {
            unsafe { (fns.backend_init)() };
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
            dyn_bridge::get()
                .map(|fns| unsafe { (fns.is_available)() != 0 })
                .unwrap_or(false)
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
            let fns = dyn_bridge::get().ok_or_else(|| {
                ForgeError::BackendUnavailable("libllama_bridge.so could not be loaded".to_string())
            })?;
            if unsafe { (fns.is_available)() == 0 } {
                return Err(ForgeError::BackendUnavailable(
                    "llama.cpp native backend is not linked in this build.".to_string(),
                ));
            }
            let c_path = CString::new(model_path.to_string_lossy().as_bytes())
                .map_err(|_| ForgeError::InvalidInput("Invalid model path".to_string()))?;
            let mut err_buf = [0u8; 512];
            let ptr = unsafe {
                (fns.load_model)(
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
                if let Some(fns) = dyn_bridge::get() {
                    unsafe { (fns.free_model)(self.handle) };
                }
                self.handle = std::ptr::null_mut();
            }
        }
        self.loaded = false;
    }

    fn is_loaded(&self) -> bool {
        self.loaded
    }

    fn prefill_prompt(&mut self, prompt: &str) -> ForgeResult<bool> {
        if !self.loaded || prompt.is_empty() {
            return Ok(false);
        }
        #[cfg(target_os = "android")]
        {
            let Some(fns) = dyn_bridge::get() else { return Ok(false); };
            let Some(prefill_fn) = fns.prefill else { return Ok(false); };
            if self.handle.is_null() { return Ok(false); }
            let Ok(c_prompt) = CString::new(prompt.as_bytes()) else { return Ok(false); };
            let rc = unsafe { prefill_fn(self.handle, c_prompt.as_ptr()) };
            Ok(rc == 0)
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = prompt;
            Ok(false)
        }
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
            let fns = dyn_bridge::get().ok_or_else(|| {
                ForgeError::BackendUnavailable("libllama_bridge.so could not be loaded".to_string())
            })?;
            let started = Instant::now();
            let c_prompt = CString::new(params.prompt.as_bytes())
                .map_err(|_| ForgeError::InvalidInput("Prompt contains null byte".to_string()))?;
            let mut state = StreamState {
                cancel_flag,
                on_token,
                collected: String::with_capacity((params.max_tokens as usize).min(1024) * 4),
            };
            let mut out_tokens: c_int = 0;
            let mut out_ttft_ms: i64 = 0;
            let mut err_buf = [0u8; 512];

            let rc = unsafe {
                (fns.generate)(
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
