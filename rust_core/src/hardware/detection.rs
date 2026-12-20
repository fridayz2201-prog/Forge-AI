//! Hardware capability detection for Android ARM64 devices (specifically Poco X3 NFC).
//! Reads `/proc/meminfo` and OS metadata safely without requiring root or special permissions.

use crate::config::{POCO_X3_OS_RESERVE_MB, SAFETY_HEADROOM_MB};
use serde::{Deserialize, Serialize};
use std::fs;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HardwareInfo {
    pub device_model: String,
    pub soc_hint: String,
    pub cpu_arch: String,
    pub cpu_cores: usize,
    pub android_version: String,
    pub total_ram_mb: u64,
    pub available_ram_mb: u64,
    pub safe_model_budget_mb: u64,
    pub available_storage_mb: u64,
    pub total_storage_mb: u64,
    pub gpu_info: String,
    pub gpu_acceleration_verified: bool,
}

impl HardwareInfo {
    /// Detects current device hardware and memory budget.
    pub fn detect(storage_path: &std::path::Path, android_version: &str, device_model: &str) -> Self {
        let (total_ram_mb, available_ram_mb) = read_meminfo_mb();
        let (total_storage_mb, available_storage_mb) = read_storage_mb(storage_path);
        let cpu_cores = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4);
        let cpu_arch = std::env::consts::ARCH.to_string();

        let safe_model_budget_mb = compute_safe_budget_mb(total_ram_mb, available_ram_mb);

        let soc_hint = if device_model.to_ascii_lowercase().contains("m2007j20")
            || device_model.to_ascii_lowercase().contains("poco x3")
            || device_model.to_ascii_lowercase().contains("surya")
        {
            "Snapdragon 732G (Kryo 470)".to_string()
        } else {
            "ARM64 Mobile SoC".to_string()
        };

        Self {
            device_model: device_model.to_string(),
            soc_hint,
            cpu_arch,
            cpu_cores,
            android_version: android_version.to_string(),
            total_ram_mb,
            available_ram_mb,
            safe_model_budget_mb,
            available_storage_mb,
            total_storage_mb,
            gpu_info: "Adreno (OpenCL unverified — using CPU NEON fallback)".to_string(),
            gpu_acceleration_verified: false,
        }
    }
}

/// Computes conservative RAM budget available for LLM loading so Android remains responsive.
pub fn compute_safe_budget_mb(total_ram_mb: u64, available_ram_mb: u64) -> u64 {
    let from_total = total_ram_mb.saturating_sub(POCO_X3_OS_RESERVE_MB);
    let from_avail = available_ram_mb.saturating_sub(SAFETY_HEADROOM_MB);
    from_total.min(from_avail)
}

/// Parses `/proc/meminfo` returning `(MemTotal MB, MemAvailable MB)`.
pub fn read_meminfo_mb() -> (u64, u64) {
    let content = match fs::read_to_string("/proc/meminfo") {
        Ok(c) => c,
        Err(_) => return (0, 0),
    };
    parse_meminfo_str(&content)
}

pub fn parse_meminfo_str(content: &str) -> (u64, u64) {
    let mut total_kb: u64 = 0;
    let mut avail_kb: u64 = 0;
    let mut free_kb: u64 = 0;

    for line in content.lines() {
        let mut parts = line.split_whitespace();
        let key = match parts.next() {
            Some(k) => k,
            None => continue,
        };
        let val = parts.next().and_then(|v| v.parse::<u64>().ok()).unwrap_or(0);
        match key {
            "MemTotal:" => total_kb = val,
            "MemAvailable:" => avail_kb = val,
            "MemFree:" => free_kb = val,
            _ => {}
        }
    }

    if avail_kb == 0 {
        // Fallback for older kernels lacking MemAvailable.
        avail_kb = free_kb;
    }
    (total_kb / 1024, avail_kb / 1024)
}

/// Queries total and available disk space on the given path using `fs2`.
pub fn read_storage_mb(path: &std::path::Path) -> (u64, u64) {
    let check_path = if path.exists() {
        path
    } else {
        path.parent().unwrap_or(std::path::Path::new("/"))
    };
    let total = fs2::total_space(check_path).unwrap_or(0) / (1024 * 1024);
    let avail = fs2::available_space(check_path).unwrap_or(0) / (1024 * 1024);
    (total, avail)
}
