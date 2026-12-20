//! Binary magic-byte format detection & lightweight GGUF header parser.
//! Never executes or trusts embedded scripts; reads only bounded header bytes.

use crate::error::{ForgeError, ForgeResult};
use crate::model::metadata::{DetectedModelInfo, ModelFormat};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::Path;

const GGUF_MAGIC: &[u8; 4] = b"GGUF";
const MAX_GGUF_STR_LEN: u64 = 4096;
const MAX_KV_SCAN: u64 = 64;

/// Detects model format using binary headers first, then filename extension hints.
/// Returns `UnsupportedFormat` only when rejecting completely invalid/empty files.
pub fn detect_model_file(path: &Path) -> ForgeResult<DetectedModelInfo> {
    let mut file = File::open(path)?;
    let file_len = file.metadata()?.len();
    if file_len < 16 {
        return Err(ForgeError::InvalidInput(
            "File is too small to be a valid model file".to_string(),
        ));
    }

    let mut magic = [0u8; 16];
    let read_n = file.read(&mut magic)?;
    let head = &magic[..read_n];

    let filename = path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();

    // 1. GGUF magic bytes ("GGUF")
    if head.len() >= 4 && &head[..4] == GGUF_MAGIC {
        file.seek(SeekFrom::Start(0))?;
        let (version, tensor_count, arch, quant_from_kv) = parse_gguf_header(&mut file)?;
        let quant = quant_from_kv.unwrap_or_else(|| infer_quant_from_name(&filename));
        let param_hint = infer_param_size_b(&filename);
        return Ok(DetectedModelInfo {
            format: ModelFormat::Gguf,
            gguf_version: Some(version),
            tensor_count: Some(tensor_count),
            architecture: arch,
            quantization: quant,
            parameter_hint_b: param_hint,
            inference_supported: true,
        });
    }

    // 2. Safetensors: 8-byte little-endian JSON header length followed by '{'
    if head.len() >= 9 {
        let header_len = u64::from_le_bytes([
            head[0], head[1], head[2], head[3], head[4], head[5], head[6], head[7],
        ]);
        if header_len > 2 && header_len < 100 * 1024 * 1024 && header_len < file_len && head[8] == b'{' {
            return Ok(DetectedModelInfo {
                format: ModelFormat::Safetensors,
                gguf_version: None,
                tensor_count: None,
                architecture: None,
                quantization: infer_quant_from_name(&filename),
                parameter_hint_b: infer_param_size_b(&filename),
                inference_supported: false,
            });
        }
    }

    // 3. TFLite: FlatBuffers identifier "TFL3" at offset 4..8
    if head.len() >= 8 && &head[4..8] == b"TFL3" {
        return Ok(DetectedModelInfo {
            format: ModelFormat::Tflite,
            gguf_version: None,
            tensor_count: None,
            architecture: None,
            quantization: infer_quant_from_name(&filename),
            parameter_hint_b: infer_param_size_b(&filename),
            inference_supported: false,
        });
    }

    // 4. Extension-based detection for ONNX / PyTorch / Safetensors fallback
    if filename.ends_with(".onnx") {
        return Ok(DetectedModelInfo {
            format: ModelFormat::Onnx,
            gguf_version: None,
            tensor_count: None,
            architecture: None,
            quantization: infer_quant_from_name(&filename),
            parameter_hint_b: infer_param_size_b(&filename),
            inference_supported: false,
        });
    }
    if filename.ends_with(".pt") || filename.ends_with(".pth") || filename.ends_with(".bin") {
        // ZIP signature (PK\x03\x04) is standard for modern PyTorch archives
        if head.len() >= 4 && &head[..4] == b"PK\x03\x04" {
            return Ok(DetectedModelInfo {
                format: ModelFormat::Pytorch,
                gguf_version: None,
                tensor_count: None,
                architecture: None,
                quantization: infer_quant_from_name(&filename),
                parameter_hint_b: infer_param_size_b(&filename),
                inference_supported: false,
            });
        }
    }

    Err(ForgeError::UnsupportedFormat(
        "Unrecognized file format. FORGE AI supports GGUF for inference, and detects Safetensors/ONNX/PyTorch/TFLite."
            .to_string(),
    ))
}

/// Parses GGUF magic, version (1..=3), tensor count, and key metadata (`general.architecture`).
fn parse_gguf_header(file: &mut File) -> ForgeResult<(u32, u64, Option<String>, Option<String>)> {
    let mut magic = [0u8; 4];
    file.read_exact(&mut magic)?;
    if &magic != GGUF_MAGIC {
        return Err(ForgeError::InvalidInput("Invalid GGUF magic".to_string()));
    }

    let version = read_u32(file)?;
    if !(1..=3).contains(&version) {
        return Err(ForgeError::UnsupportedFormat(format!(
            "Unsupported GGUF version {version}"
        )));
    }

    let tensor_count = if version == 1 {
        read_u32(file)? as u64
    } else {
        read_u64(file)?
    };
    let kv_count = if version == 1 {
        read_u32(file)? as u64
    } else {
        read_u64(file)?
    };

    let mut arch: Option<String> = None;
    let mut quant_hint: Option<String> = None;

    // Scan a bounded subset of KV entries to stay safe against crafted headers.
    let to_scan = kv_count.min(MAX_KV_SCAN);
    for _ in 0..to_scan {
        let key = match read_gguf_string(file, version) {
            Ok(k) => k,
            Err(_) => break,
        };
        let vtype = match read_u32(file) {
            Ok(t) => t,
            Err(_) => break,
        };

        if key == "general.architecture" && vtype == 8 {
            arch = read_gguf_string(file, version).ok();
        } else if key == "general.file_type" && vtype == 4 {
            if let Ok(ft) = read_u32(file) {
                quant_hint = map_gguf_file_type(ft).map(|s| s.to_string());
            }
        } else if skip_gguf_value(file, vtype, version).is_err() {
            break;
        }

        if arch.is_some() && quant_hint.is_some() {
            break;
        }
    }

    Ok((version, tensor_count, arch, quant_hint))
}

fn read_u32(r: &mut impl Read) -> ForgeResult<u32> {
    let mut buf = [0u8; 4];
    r.read_exact(&mut buf)?;
    Ok(u32::from_le_bytes(buf))
}

fn read_u64(r: &mut impl Read) -> ForgeResult<u64> {
    let mut buf = [0u8; 8];
    r.read_exact(&mut buf)?;
    Ok(u64::from_le_bytes(buf))
}

fn read_gguf_string(r: &mut impl Read, version: u32) -> ForgeResult<String> {
    let len = if version == 1 {
        read_u32(r)? as u64
    } else {
        read_u64(r)?
    };
    if len > MAX_GGUF_STR_LEN {
        return Err(ForgeError::InvalidInput(
            "GGUF header string exceeds safe limit".to_string(),
        ));
    }
    let mut buf = vec![0u8; len as usize];
    r.read_exact(&mut buf)?;
    Ok(String::from_utf8_lossy(&buf).to_string())
}

fn skip_gguf_value(file: &mut File, vtype: u32, version: u32) -> ForgeResult<()> {
    match vtype {
        0 | 1 | 7 => {
            file.seek(SeekFrom::Current(1))?;
        }
        2 | 3 => {
            file.seek(SeekFrom::Current(2))?;
        }
        4 | 5 | 6 => {
            file.seek(SeekFrom::Current(4))?;
        }
        10 | 11 | 12 => {
            file.seek(SeekFrom::Current(8))?;
        }
        8 => {
            let len = if version == 1 {
                read_u32(file)? as i64
            } else {
                read_u64(file)? as i64
            };
            if len < 0 || len > 16 * 1024 * 1024 {
                return Err(ForgeError::InvalidInput("Oversized GGUF string".to_string()));
            }
            file.seek(SeekFrom::Current(len))?;
        }
        9 => {
            // Array: element type (u32), count (u64/u32), then elements
            let elem_type = read_u32(file)?;
            let count = if version == 1 {
                read_u32(file)? as u64
            } else {
                read_u64(file)?
            };
            // Bail out on huge arrays (e.g. tokenizer vocab) — caller stops scanning gracefully
            if count > 4_096 {
                return Err(ForgeError::InvalidInput("Skipping large GGUF array".to_string()));
            }
            for _ in 0..count {
                skip_gguf_value(file, elem_type, version)?;
            }
        }
        _ => return Err(ForgeError::InvalidInput(format!("Unknown GGUF type {vtype}"))),
    }
    Ok(())
}

fn map_gguf_file_type(ft: u32) -> Option<&'static str> {
    match ft {
        0 => Some("F32"),
        1 => Some("F16"),
        2 => Some("Q4_0"),
        3 => Some("Q4_1"),
        7 => Some("Q8_0"),
        8 => Some("Q5_0"),
        9 => Some("Q5_1"),
        10 => Some("Q2_K"),
        11 => Some("Q3_K_S"),
        12 => Some("Q3_K_M"),
        13 => Some("Q3_K_L"),
        14 => Some("Q4_K_S"),
        15 => Some("Q4_K_M"),
        16 => Some("Q5_K_S"),
        17 => Some("Q5_K_M"),
        18 => Some("Q6_K"),
        _ => None,
    }
}

/// Extracts common quantization labels from filenames when header metadata lacks one.
pub fn infer_quant_from_name(filename: &str) -> String {
    let lower = filename.to_ascii_lowercase();
    let known = [
        "iq2_xxs", "iq2_xs", "iq3_xxs", "iq4_xs", "q2_k", "q3_k_s", "q3_k_m", "q3_k_l", "q4_k_s",
        "q4_k_m", "q4_0", "q4_1", "q5_k_s", "q5_k_m", "q5_0", "q5_1", "q6_k", "q8_0", "f16",
        "fp16", "bf16", "f32",
    ];
    for q in known {
        if lower.contains(q) {
            return q.to_ascii_uppercase();
        }
    }
    "Unknown".to_string()
}

/// Estimates parameter count in billions from filename patterns like `0.5b`, `1.5b`, `3b`, `7b`.
pub fn infer_param_size_b(filename: &str) -> Option<f32> {
    let lower = filename.to_ascii_lowercase();
    for token in lower.split(|c: char| !c.is_ascii_alphanumeric() && c != '.') {
        if let Some(num) = token.strip_suffix('b') {
            if let Ok(val) = num.parse::<f32>() {
                if (0.05..=200.0).contains(&val) {
                    return Some(val);
                }
            }
        }
    }
    None
}
