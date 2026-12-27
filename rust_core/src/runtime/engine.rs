//! Inference engine trait isolating llama.cpp from the rest of FORGE AI.

use crate::error::ForgeResult;
use serde::{Deserialize, Serialize};
use std::path::Path;
use std::sync::atomic::AtomicBool;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LoadConfig {
    pub context_length: u32,
    pub threads: u32,
    pub use_mmap: bool,
    pub use_mlock: bool,
    pub gpu_layers: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GenerationParams {
    pub prompt: String,
    pub temperature: f32,
    pub max_tokens: u32,
    pub top_p: f32,
    pub repeat_penalty: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GenerationOutput {
    pub text: String,
    pub tokens_generated: u32,
    pub ttft_ms: u64,
    pub total_duration_ms: u64,
    pub cancelled: bool,
}

pub trait InferenceEngine: Send + Sync {
    fn backend_name(&self) -> &str;
    fn is_backend_available(&self) -> bool;
    fn load_model(&mut self, model_path: &Path, cfg: &LoadConfig) -> ForgeResult<()>;
    fn unload_model(&mut self);
    fn is_loaded(&self) -> bool;
    fn prefill_prompt(&mut self, _prompt: &str) -> ForgeResult<bool> {
        Ok(false)
    }
    fn generate_streaming(
        &mut self,
        params: &GenerationParams,
        cancel_flag: &AtomicBool,
        on_token: &mut dyn FnMut(&str),
    ) -> ForgeResult<GenerationOutput>;
}
