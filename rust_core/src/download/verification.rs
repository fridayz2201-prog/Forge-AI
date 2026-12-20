//! Disk space check and SHA-256 verification helpers for downloaded model files.

use crate::error::{ForgeError, ForgeResult};
use crate::hardware::detection::read_storage_mb;
use crate::security::validation::{sha256_file, verify_sha256};
use std::path::Path;

/// Verifies sufficient free storage exists for an expected download size (+128 MB margin).
pub fn ensure_disk_space(target_dir: &Path, expected_total_bytes: Option<u64>, already_bytes: u64) -> ForgeResult<()> {
    let (_, free_mb) = read_storage_mb(target_dir);
    if free_mb == 0 {
        return Ok(()); // Unknown filesystem stat; let OS enforce write limits.
    }
    let remaining_bytes = expected_total_bytes.unwrap_or(0).saturating_sub(already_bytes);
    let needed_mb = (remaining_bytes / (1024 * 1024)) + 128;
    if free_mb < needed_mb {
        return Err(ForgeError::InsufficientStorage(format!(
            "Need at least {needed_mb} MB free to finish download, only {free_mb} MB available"
        )));
    }
    Ok(())
}

/// Computes SHA-256 and validates against optional expected digest.
pub fn verify_downloaded_file(path: &Path, expected_sha256: Option<&str>) -> ForgeResult<String> {
    if let Some(expected) = expected_sha256.map(str::trim).filter(|s| !s.is_empty()) {
        if !verify_sha256(path, expected)? {
            return Err(ForgeError::Integrity(
                "Downloaded file SHA-256 does not match expected checksum".to_string(),
            ));
        }
        return Ok(expected.to_ascii_lowercase());
    }
    sha256_file(path)
}
