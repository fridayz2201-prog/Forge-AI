//! Hardware-aware configuration & validated user settings.
//! Defaults are tuned conservatively for the Poco X3 NFC (8GB RAM, Snapdragon 732G).

use crate::error::{ForgeError, ForgeResult};
use serde::{Deserialize, Serialize};

/// Conservative memory reserved for Android 12 OS + SystemUI + background apps (in MB).
pub const POCO_X3_OS_RESERVE_MB: u64 = 2_560;
/// Additional safety headroom kept free even beyond OS reserve (in MB).
pub const SAFETY_HEADROOM_MB: u64 = 512;
/// Hard ceiling for context length in low-memory mode.
pub const LOW_MEM_MAX_CTX: u32 = 1_024;
/// Hard ceiling for CPU threads to avoid saturating all 8 Kryo 470 cores & overheating.
pub const MAX_ALLOWED_THREADS: u32 = 8;
/// Default CPU threads leaving 2 cores free for Android UI & thermal headroom.
pub const DEFAULT_THREADS: u32 = 6;
/// Idle auto-unload timeout in seconds (10 minutes).
pub const DEFAULT_IDLE_UNLOAD_SECS: u64 = 600;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppSettings {
    pub dark_mode: bool,
    pub low_memory_mode: bool,
    pub cpu_threads: u32,
    pub context_length: u32,
    pub default_model_id: Option<String>,
    pub download_dir: String,
    pub idle_unload_seconds: u64,
    pub enable_gpu_experimental: bool,
    pub temperature: f32,
    pub max_gen_tokens: u32,
    pub default_system_prompt: String,
    pub privacy_disable_remote_checks: bool,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            dark_mode: true,
            low_memory_mode: false,
            cpu_threads: DEFAULT_THREADS,
            context_length: 2_048,
            default_model_id: None,
            download_dir: "models".to_string(),
            idle_unload_seconds: DEFAULT_IDLE_UNLOAD_SECS,
            // Never enable Adreno 618 GPU acceleration by default without verification.
            enable_gpu_experimental: false,
            temperature: 0.7,
            max_gen_tokens: 512,
            default_system_prompt:
                "You are a concise, helpful assistant running completely offline on Android."
                    .to_string(),
            privacy_disable_remote_checks: true,
        }
    }
}

impl AppSettings {
    /// Validates every setting before persisting or applying to the runtime.
    pub fn validate(&self) -> ForgeResult<()> {
        if self.cpu_threads == 0 || self.cpu_threads > MAX_ALLOWED_THREADS {
            return Err(ForgeError::InvalidInput(format!(
                "CPU threads must be between 1 and {MAX_ALLOWED_THREADS}"
            )));
        }
        if self.context_length < 256 || self.context_length > 8_192 {
            return Err(ForgeError::InvalidInput(
                "Context length must be between 256 and 8192 tokens".to_string(),
            ));
        }
        if self.low_memory_mode && self.context_length > LOW_MEM_MAX_CTX {
            return Err(ForgeError::InvalidInput(format!(
                "In low-memory mode, context length cannot exceed {LOW_MEM_MAX_CTX} tokens"
            )));
        }
        if !(0.0..=2.0).contains(&self.temperature) || self.temperature.is_nan() {
            return Err(ForgeError::InvalidInput(
                "Temperature must be between 0.0 and 2.0".to_string(),
            ));
        }
        if self.max_gen_tokens < 16 || self.max_gen_tokens > 4_096 {
            return Err(ForgeError::InvalidInput(
                "Max generation tokens must be between 16 and 4096".to_string(),
            ));
        }
        if self.download_dir.trim().is_empty()
            || self.download_dir.contains("..")
            || self.download_dir.contains('\0')
        {
            return Err(ForgeError::Security(
                "Invalid download directory path".to_string(),
            ));
        }
        Ok(())
    }

    /// Returns effective runtime threads respecting low-memory / thermal mode.
    pub fn effective_threads(&self) -> u32 {
        if self.low_memory_mode {
            self.cpu_threads.min(4)
        } else {
            self.cpu_threads.min(6)
        }
    }

    /// Returns effective context length respecting low-memory mode.
    pub fn effective_context_length(&self) -> u32 {
        if self.low_memory_mode {
            self.context_length.min(LOW_MEM_MAX_CTX)
        } else {
            self.context_length
        }
    }
}
