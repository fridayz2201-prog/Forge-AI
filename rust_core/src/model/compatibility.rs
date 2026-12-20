//! Conservative RAM estimation & compatibility verdicts tuned for Poco X3 NFC (8GB RAM).
//! Never assumes file size alone guarantees a model will run cleanly.

use crate::model::metadata::{CompatibilityLevel, CompatibilityReport, ModelFormat};

/// Estimates runtime RAM footprint (MB) including weights, KV cache, and compute buffers.
pub fn estimate_required_ram_mb(
    file_size_bytes: u64,
    context_length: u32,
    parameter_hint_b: Option<f32>,
    low_memory_mode: bool,
) -> u64 {
    let weights_mb = file_size_bytes / (1024 * 1024);

    // KV cache scales with context length and model size (~0.18-0.45 MB/token depending on layers).
    let params = parameter_hint_b.unwrap_or_else(|| (weights_mb as f32 / 650.0).max(0.5));
    let kv_bytes_per_token = if params <= 1.5 {
        64.0 * 1024.0
    } else if params <= 3.5 {
        128.0 * 1024.0
    } else if params <= 5.0 {
        192.0 * 1024.0
    } else {
        280.0 * 1024.0
    };
    let kv_cache_mb = ((context_length as f64 * kv_bytes_per_token) / (1024.0 * 1024.0)).ceil() as u64;

    // llama.cpp compute buffer + mmap working set + tokenizer overhead.
    let compute_overhead_mb = if low_memory_mode { 280 } else { 420 };
    // Extra 15% safety margin because file size does not capture dequantized temp tensors.
    let margin_mb = (weights_mb as f64 * 0.15).ceil() as u64;

    weights_mb + kv_cache_mb + compute_overhead_mb + margin_mb
}

/// Evaluates whether a model can safely run on the current hardware budget.
pub fn evaluate_compatibility(
    format: &ModelFormat,
    file_size_bytes: u64,
    parameter_hint_b: Option<f32>,
    context_length: u32,
    available_budget_mb: u64,
    low_memory_mode: bool,
) -> CompatibilityReport {
    let estimated_ram_mb = estimate_required_ram_mb(
        file_size_bytes,
        context_length,
        parameter_hint_b,
        low_memory_mode,
    );

    if !format.is_inference_supported() {
        return CompatibilityReport {
            level: CompatibilityLevel::Unsupported,
            can_load: false,
            requires_confirmation: false,
            estimated_ram_mb,
            available_budget_mb,
            reason: format!(
                "{} format was detected, but local inference currently supports GGUF only.",
                format.as_str()
            ),
            recommendation: "Convert or download a GGUF quantized variant (Q2_K, Q3_K_M, or Q4_K_M).".to_string(),
        };
    }

    let params = parameter_hint_b.unwrap_or(0.0);

    // Hard warning if estimated RAM exceeds safe budget.
    if estimated_ram_mb > available_budget_mb {
        return CompatibilityReport {
            level: CompatibilityLevel::HighRisk,
            can_load: true,
            requires_confirmation: true,
            estimated_ram_mb,
            available_budget_mb,
            reason: format!(
                "Estimated RAM ({estimated_ram_mb} MB) exceeds safe available budget ({available_budget_mb} MB). Loading may trigger Android OOM kill."
            ),
            recommendation: "Enable Low-Memory Mode, lower context to 512–1024, or use a 0.5B–3B Q2_K/Q3_K_M model.".to_string(),
        };
    }

    // 7B+ warning even if memory looks borderline.
    if params >= 6.5 {
        return CompatibilityReport {
            level: CompatibilityLevel::HighRisk,
            can_load: true,
            requires_confirmation: true,
            estimated_ram_mb,
            available_budget_mb,
            reason: format!(
                "Large ~{params:.1}B model is heavy for Poco X3 NFC 8GB RAM and Snapdragon 732G."
            ),
            recommendation: "Prefer 0.5B–3B GGUF models for responsive speed and thermal stability.".to_string(),
        };
    }

    // 4B models are experimental on Poco X3 NFC 8GB.
    if params >= 3.6 || estimated_ram_mb > (available_budget_mb as f64 * 0.80) as u64 {
        return CompatibilityReport {
            level: CompatibilityLevel::Experimental,
            can_load: true,
            requires_confirmation: true,
            estimated_ram_mb,
            available_budget_mb,
            reason: format!(
                "Experimental fit: estimated {estimated_ram_mb} MB uses over 80% of safe budget ({available_budget_mb} MB) or ~4B scale."
            ),
            recommendation: "Close background apps and lower context length to 1024 tokens before loading.".to_string(),
        };
    }

    if estimated_ram_mb <= (available_budget_mb as f64 * 0.55) as u64 {
        CompatibilityReport {
            level: CompatibilityLevel::Optimal,
            can_load: true,
            requires_confirmation: false,
            estimated_ram_mb,
            available_budget_mb,
            reason: format!(
                "Comfortable fit ({estimated_ram_mb} MB estimated vs {available_budget_mb} MB safe budget)."
            ),
            recommendation: "Recommended for everyday offline chat on Poco X3 NFC.".to_string(),
        }
    } else {
        CompatibilityReport {
            level: CompatibilityLevel::Compatible,
            can_load: true,
            requires_confirmation: false,
            estimated_ram_mb,
            available_budget_mb,
            reason: format!(
                "Good fit ({estimated_ram_mb} MB estimated vs {available_budget_mb} MB safe budget)."
            ),
            recommendation: "Runs reliably on CPU NEON; keep context at 1024–2048 tokens.".to_string(),
        }
    }
}
