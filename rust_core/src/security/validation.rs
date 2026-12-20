//! Security validation: path traversal defense, HTTPS-only checks, filename sanitization,
//! and SHA-256 verification. Treats all URLs, filenames, and metadata as untrusted input.

use crate::error::{ForgeError, ForgeResult};
use sha2::{Digest, Sha256};
use std::fs::File;
use std::io::{BufReader, Read};
use std::path::{Component, Path, PathBuf};
use url::Url;

/// Maximum single-file model size allowed (16 GiB sanity ceiling for Android storage).
pub const MAX_MODEL_FILE_BYTES: u64 = 16 * 1024 * 1024 * 1024;

/// Rejects any non-HTTPS URL, embedded credentials, or unsafe control characters.
pub fn validate_download_url(raw: &str) -> ForgeResult<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 2_048 {
        return Err(ForgeError::InvalidInput("Invalid URL length".to_string()));
    }
    if trimmed.chars().any(|c| c.is_control()) {
        return Err(ForgeError::Security(
            "URL contains forbidden control characters".to_string(),
        ));
    }

    let url = Url::parse(trimmed)
        .map_err(|e| ForgeError::InvalidInput(format!("Malformed URL: {e}")))?;

    if url.scheme() != "https" {
        return Err(ForgeError::Security(
            "Only HTTPS URLs are permitted for remote model downloads".to_string(),
        ));
    }
    if url.host_str().is_none() {
        return Err(ForgeError::InvalidInput("URL is missing a host".to_string()));
    }
    if !url.username().is_empty() || url.password().is_some() {
        return Err(ForgeError::Security(
            "Embedded credentials in URLs are not permitted".to_string(),
        ));
    }
    Ok(url)
}

/// Sanitizes an untrusted filename so it cannot escape its destination directory.
pub fn sanitize_filename(name: &str) -> ForgeResult<String> {
    let base = name
        .trim()
        .replace('\\', "/")
        .split('/')
        .last()
        .unwrap_or("")
        .to_string();

    if base.is_empty() || base == "." || base == ".." {
        return Err(ForgeError::Security("Invalid or empty filename".to_string()));
    }

    let cleaned: String = base
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ' ') {
                c
            } else {
                '_'
            }
        })
        .collect();

    let cleaned = cleaned.trim().trim_matches('.').to_string();
    if cleaned.is_empty() || cleaned.contains("..") {
        return Err(ForgeError::Security(
            "Filename failed sanitization".to_string(),
        ));
    }
    Ok(cleaned)
}

/// Resolves a candidate relative path inside `base_dir`, blocking any path traversal.
pub fn safe_join_inside(base_dir: &Path, untrusted_rel: &str) -> ForgeResult<PathBuf> {
    if untrusted_rel.contains('\0') {
        return Err(ForgeError::Security(
            "Null byte detected in path".to_string(),
        ));
    }
    let rel_path = Path::new(untrusted_rel);
    if rel_path.is_absolute() {
        return Err(ForgeError::Security(
            "Absolute path not permitted inside managed directory".to_string(),
        ));
    }

    let mut result = base_dir.to_path_buf();
    for component in rel_path.components() {
        match component {
            Component::Normal(part) => result.push(part),
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(ForgeError::Security(format!(
                    "Path traversal blocked for '{untrusted_rel}'"
                )));
            }
        }
    }
    Ok(result)
}

/// Verifies a file path does not escape `base_dir` (even after normalization).
pub fn ensure_within_dir(base_dir: &Path, target: &Path) -> ForgeResult<()> {
    let base_canon = base_dir
        .canonicalize()
        .map_err(|e| ForgeError::Io(format!("Cannot canonicalize base dir: {e}")))?;
    let target_canon = target
        .canonicalize()
        .map_err(|e| ForgeError::Io(format!("Cannot canonicalize target path: {e}")))?;
    if !target_canon.starts_with(&base_canon) {
        return Err(ForgeError::Security(
            "Target path escapes allowed directory".to_string(),
        ));
    }
    Ok(())
}

/// Computes lowercase hex SHA-256 hash of a file using streaming reads (low RAM usage).
pub fn sha256_file(path: &Path) -> ForgeResult<String> {
    let file = File::open(path)?;
    let mut reader = BufReader::with_capacity(256 * 1024, file);
    let mut hasher = Sha256::new();
    let mut buffer = [0u8; 64 * 1024];

    loop {
        let n = reader.read(&mut buffer)?;
        if n == 0 {
            break;
        }
        hasher.update(&buffer[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

/// Verifies a file matches an expected SHA-256 hex digest (constant-length, case-insensitive).
pub fn verify_sha256(path: &Path, expected_hex: &str) -> ForgeResult<bool> {
    let expected = expected_hex.trim().to_ascii_lowercase();
    if expected.len() != 64 || !expected.chars().all(|c| c.is_ascii_hexdigit()) {
        return Err(ForgeError::InvalidInput(
            "Expected SHA-256 digest must be 64 hexadecimal characters".to_string(),
        ));
    }
    let actual = sha256_file(path)?;
    Ok(actual == expected)
}

/// Rejects filenames pointing to executable scripts or binaries masquerading as models.
pub fn is_forbidden_executable_ext(filename: &str) -> bool {
    let lower = filename.to_ascii_lowercase();
    [
        ".sh", ".py", ".apk", ".dex", ".so", ".exe", ".bat", ".js", ".jar", ".elf",
    ]
    .iter()
    .any(|ext| lower.ends_with(ext))
}
