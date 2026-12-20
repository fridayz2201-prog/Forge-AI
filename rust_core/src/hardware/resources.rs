//! Live runtime resource snapshot (memory, CPU usage, storage).

use crate::hardware::detection::{read_meminfo_mb, read_storage_mb};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::Path;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ResourceSnapshot {
    pub total_ram_mb: u64,
    pub available_ram_mb: u64,
    pub used_ram_mb: u64,
    pub cpu_usage_percent: Option<f32>,
    pub process_rss_mb: u64,
    pub available_storage_mb: u64,
    pub total_storage_mb: u64,
    pub thermal_celsius: Option<f32>,
    pub low_memory_warning: bool,
}

impl ResourceSnapshot {
    pub fn capture(storage_path: &Path) -> Self {
        let (total_ram_mb, available_ram_mb) = read_meminfo_mb();
        let used_ram_mb = total_ram_mb.saturating_sub(available_ram_mb);
        let (total_storage_mb, available_storage_mb) = read_storage_mb(storage_path);
        let process_rss_mb = read_process_rss_mb();
        let cpu_usage_percent = read_proc_stat_cpu_ratio();
        let thermal_celsius = read_thermal_celsius();
        let low_memory_warning = available_ram_mb > 0 && available_ram_mb < 1_024;

        Self {
            total_ram_mb,
            available_ram_mb,
            used_ram_mb,
            cpu_usage_percent,
            process_rss_mb,
            available_storage_mb,
            total_storage_mb,
            thermal_celsius,
            low_memory_warning,
        }
    }
}

/// Reads current process resident set size (VmRSS) from `/proc/self/status`.
pub fn read_process_rss_mb() -> u64 {
    let status = match fs::read_to_string("/proc/self/status") {
        Ok(s) => s,
        Err(_) => return 0,
    };
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("VmRSS:") {
            let kb = rest
                .split_whitespace()
                .next()
                .and_then(|v| v.parse::<u64>().ok())
                .unwrap_or(0);
            return kb / 1024;
        }
    }
    0
}

/// Best-effort CPU load snapshot from `/proc/stat` (returns None if Android SELinux blocks it).
fn read_proc_stat_cpu_ratio() -> Option<f32> {
    let stat = fs::read_to_string("/proc/stat").ok()?;
    let first = stat.lines().next()?;
    let nums: Vec<u64> = first
        .split_whitespace()
        .skip(1)
        .filter_map(|s| s.parse::<u64>().ok())
        .collect();
    if nums.len() < 4 {
        return None;
    }
    let idle = nums[3] + nums.get(4).copied().unwrap_or(0);
    let total: u64 = nums.iter().sum();
    if total == 0 {
        return None;
    }
    let busy = total.saturating_sub(idle);
    Some(((busy as f64 / total as f64) * 100.0) as f32)
}

/// Best-effort CPU/SoC thermal zone reading (returns None if restricted by Android SELinux).
fn read_thermal_celsius() -> Option<f32> {
    for i in 0..8 {
        let path = format!("/sys/class/thermal/thermal_zone{i}/temp");
        if let Ok(raw) = fs::read_to_string(path) {
            if let Ok(val) = raw.trim().parse::<f32>() {
                let celsius = if val > 1_000.0 { val / 1_000.0 } else { val };
                if (10.0..=110.0).contains(&celsius) {
                    return Some(celsius);
                }
            }
        }
    }
    None
}
