//! Model metadata types shared across storage, compatibility, UI, and JNI.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum ModelFormat {
    Gguf,
    Safetensors,
    Onnx,
    Pytorch,
    Tflite,
    Unknown,
}

impl ModelFormat {
    pub fn as_str(&self) -> &'static str {
        match self {
            ModelFormat::Gguf => "GGUF",
            ModelFormat::Safetensors => "Safetensors",
            ModelFormat::Onnx => "ONNX",
            ModelFormat::Pytorch => "PyTorch",
            ModelFormat::Tflite => "TFLite",
            ModelFormat::Unknown => "Unknown",
        }
    }

    pub fn from_db(s: &str) -> Self {
        match s.to_ascii_uppercase().as_str() {
            "GGUF" => ModelFormat::Gguf,
            "SAFETENSORS" => ModelFormat::Safetensors,
            "ONNX" => ModelFormat::Onnx,
            "PYTORCH" => ModelFormat::Pytorch,
            "TFLITE" => ModelFormat::Tflite,
            _ => ModelFormat::Unknown,
        }
    }

    /// Only GGUF has a live integrated inference runtime (llama.cpp).
    pub fn is_inference_supported(&self) -> bool {
        matches!(self, ModelFormat::Gguf)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum CompatibilityLevel {
    Optimal,
    Compatible,
    Experimental,
    HighRisk,
    Unsupported,
}

impl CompatibilityLevel {
    pub fn as_str(&self) -> &'static str {
        match self {
            CompatibilityLevel::Optimal => "Optimal",
            CompatibilityLevel::Compatible => "Compatible",
            CompatibilityLevel::Experimental => "Experimental",
            CompatibilityLevel::HighRisk => "High Risk",
            CompatibilityLevel::Unsupported => "Unsupported",
        }
    }

    pub fn from_db(s: &str) -> Self {
        match s {
            "Optimal" => CompatibilityLevel::Optimal,
            "Compatible" => CompatibilityLevel::Compatible,
            "Experimental" => CompatibilityLevel::Experimental,
            "High Risk" => CompatibilityLevel::HighRisk,
            _ => CompatibilityLevel::Unsupported,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CompatibilityReport {
    pub level: CompatibilityLevel,
    pub can_load: bool,
    pub requires_confirmation: bool,
    pub estimated_ram_mb: u64,
    pub available_budget_mb: u64,
    pub reason: String,
    pub recommendation: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ModelRecord {
    pub id: String,
    pub name: String,
    pub file_path: String,
    pub format: ModelFormat,
    pub file_size_bytes: u64,
    pub sha256: String,
    pub quantization: String,
    pub architecture: Option<String>,
    pub parameter_hint_b: Option<f32>,
    pub gguf_version: Option<u32>,
    pub import_source: String,
    pub compatibility_status: String,
    pub estimated_ram_mb: u64,
    pub runtime_status: String,
    pub last_used_at: Option<String>,
    pub created_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DetectedModelInfo {
    pub format: ModelFormat,
    pub gguf_version: Option<u32>,
    pub tensor_count: Option<u64>,
    pub architecture: Option<String>,
    pub quantization: String,
    pub parameter_hint_b: Option<f32>,
    pub inference_supported: bool,
}
