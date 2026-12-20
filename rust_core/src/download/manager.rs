//! Async HTTPS resumable model downloader with streaming disk writes,
//! HTTP Range resume, pause/cancel, retry backoff, and integrity verification.

use crate::download::progress::{DownloadControl, DownloadProgress, DownloadStatus};
use crate::download::verification::{ensure_disk_space, verify_downloaded_file};
use crate::error::{ForgeError, ForgeResult};
use crate::hardware::detection::HardwareInfo;
use crate::model::importer::register_downloaded_model;
use crate::model::metadata::ModelRecord;
use crate::security::validation::{
    is_forbidden_executable_ext, safe_join_inside, sanitize_filename, validate_download_url,
};
use crate::storage::database::{DownloadRecord, ForgeDatabase};
use chrono::Utc;
use futures_util::StreamExt;
use reqwest::header::{RANGE, CONTENT_RANGE};
use reqwest::{Client, StatusCode};
use std::path::Path;
use std::time::Duration;
use tokio::fs::{self, OpenOptions};
use tokio::io::AsyncWriteExt;
use uuid::Uuid;

const MAX_RETRIES: u32 = 3;

/// Builds a TLS-verified HTTPS-only HTTP client with conservative timeouts.
pub fn build_secure_client() -> ForgeResult<Client> {
    Client::builder()
        .https_only(true)
        .connect_timeout(Duration::from_secs(20))
        .timeout(Duration::from_secs(3_600))
        .user_agent("FORGE-AI-Android/0.1")
        .build()
        .map_err(|e| ForgeError::Download(format!("Failed to initialize HTTP client: {e}")))
}

/// Computes the resume byte offset from an existing `.part` file.
pub fn resume_offset_for_part(part_path: &Path) -> u64 {
    std::fs::metadata(part_path).map(|m| m.len()).unwrap_or(0)
}

/// Parses total size from a `Content-Range: bytes START-END/TOTAL` header.
pub fn parse_content_range_total(header_val: &str) -> Option<u64> {
    let total_str = header_val.split('/').nth(1)?.trim();
    if total_str == "*" {
        return None;
    }
    total_str.parse::<u64>().ok()
}

/// Normalizes common Hugging Face `/blob/` links to direct `/resolve/` download URLs.
pub fn normalize_model_url(raw: &str) -> String {
    if raw.contains("huggingface.co/") && raw.contains("/blob/") {
        raw.replace("/blob/", "/resolve/")
    } else {
        raw.to_string()
    }
}

/// Downloads a model file over HTTPS with resume support, streaming writes, and SHA-256 check.
#[allow(clippy::too_many_arguments)]
pub async fn download_model_https<F>(
    db: &ForgeDatabase,
    raw_url: &str,
    preferred_name: Option<&str>,
    expected_sha256: Option<&str>,
    managed_models_dir: &Path,
    hw: &HardwareInfo,
    context_length: u32,
    low_memory_mode: bool,
    control: DownloadControl,
    mut on_progress: F,
) -> ForgeResult<ModelRecord>
where
    F: FnMut(DownloadProgress),
{
    let normalized = normalize_model_url(raw_url);
    let url = validate_download_url(&normalized)?;

    let derived_name = preferred_name
        .filter(|s| !s.trim().is_empty())
        .or_else(|| url.path_segments().and_then(|mut s| s.next_back()))
        .unwrap_or("model.gguf");
    let file_name = sanitize_filename(derived_name)?;

    if is_forbidden_executable_ext(&file_name) {
        return Err(ForgeError::Security(
            "Refusing to download executable file types".to_string(),
        ));
    }

    fs::create_dir_all(managed_models_dir).await?;
    let dest_path = safe_join_inside(managed_models_dir, &file_name)?;
    let part_path = safe_join_inside(managed_models_dir, &format!("{file_name}.part"))?;
    let download_id = Uuid::new_v4().to_string();

    let client = build_secure_client()?;
    let mut attempt = 0u32;
    let mut downloaded = resume_offset_for_part(&part_path);
    let mut total_bytes: Option<u64> = None;

    let mut db_rec = DownloadRecord {
        id: download_id.clone(),
        url: url.to_string(),
        file_name: file_name.clone(),
        dest_path: dest_path.to_string_lossy().to_string(),
        bytes_downloaded: downloaded,
        total_bytes: None,
        expected_sha256: expected_sha256.map(|s| s.to_string()),
        status: DownloadStatus::Downloading.as_str().to_string(),
        error_message: None,
        updated_at: Utc::now().to_rfc3339(),
    };
    db.upsert_download(&db_rec)?;

    loop {
        if control.is_cancelled() {
            let _ = fs::remove_file(&part_path).await;
            db_rec.status = DownloadStatus::Cancelled.as_str().to_string();
            db_rec.updated_at = Utc::now().to_rfc3339();
            let _ = db.upsert_download(&db_rec);
            return Err(ForgeError::Cancelled);
        }
        if control.is_paused() {
            db_rec.status = DownloadStatus::Paused.as_str().to_string();
            db_rec.bytes_downloaded = downloaded;
            db_rec.updated_at = Utc::now().to_rfc3339();
            let _ = db.upsert_download(&db_rec);
            return Err(ForgeError::Cancelled);
        }

        let mut req = client.get(url.clone());
        if downloaded > 0 {
            req = req.header(RANGE, format!("bytes={downloaded}-"));
        }

        let resp = match req.send().await {
            Ok(r) => r,
            Err(e) => {
                attempt += 1;
                if attempt > MAX_RETRIES {
                    db_rec.status = DownloadStatus::Failed.as_str().to_string();
                    db_rec.error_message = Some(e.to_string());
                    db_rec.updated_at = Utc::now().to_rfc3339();
                    let _ = db.upsert_download(&db_rec);
                    return Err(ForgeError::Download(format!("Network error after retries: {e}")));
                }
                tokio::time::sleep(Duration::from_secs(2u64.pow(attempt))).await;
                continue;
            }
        };

        let status = resp.status();
        if status == StatusCode::UNAUTHORIZED || status == StatusCode::FORBIDDEN {
            let msg = "Repository requires authentication. Configure secure authentication support before downloading gated models.".to_string();
            db_rec.status = DownloadStatus::Failed.as_str().to_string();
            db_rec.error_message = Some(msg.clone());
            db_rec.updated_at = Utc::now().to_rfc3339();
            let _ = db.upsert_download(&db_rec);
            return Err(ForgeError::AuthRequired(msg));
        }
        if !(status.is_success() || status == StatusCode::PARTIAL_CONTENT) {
            let msg = format!("Server returned HTTP {status}");
            db_rec.status = DownloadStatus::Failed.as_str().to_string();
            db_rec.error_message = Some(msg.clone());
            db_rec.updated_at = Utc::now().to_rfc3339();
            let _ = db.upsert_download(&db_rec);
            return Err(ForgeError::Download(msg));
        }

        let is_resume = status == StatusCode::PARTIAL_CONTENT;
        if !is_resume && downloaded > 0 {
            // Server ignored Range header; restart cleanly.
            downloaded = 0;
        }

        total_bytes = if is_resume {
            resp.headers()
                .get(CONTENT_RANGE)
                .and_then(|v| v.to_str().ok())
                .and_then(parse_content_range_total)
                .or(total_bytes)
        } else {
            resp.content_length().map(|len| len + downloaded)
        };

        ensure_disk_space(managed_models_dir, total_bytes, downloaded)?;

        let mut file = if is_resume {
            OpenOptions::new().append(true).create(true).open(&part_path).await?
        } else {
            OpenOptions::new().write(true).truncate(true).create(true).open(&part_path).await?
        };

        let mut stream = resp.bytes_stream();
        let mut last_report_bytes = downloaded;
        let mut interrupted = false;

        while let Some(chunk_res) = stream.next().await {
            if control.is_cancelled() {
                file.flush().await?;
                drop(file);
                let _ = fs::remove_file(&part_path).await;
                db_rec.status = DownloadStatus::Cancelled.as_str().to_string();
                db_rec.updated_at = Utc::now().to_rfc3339();
                let _ = db.upsert_download(&db_rec);
                return Err(ForgeError::Cancelled);
            }
            if control.is_paused() {
                file.flush().await?;
                db_rec.bytes_downloaded = downloaded;
                db_rec.total_bytes = total_bytes;
                db_rec.status = DownloadStatus::Paused.as_str().to_string();
                db_rec.updated_at = Utc::now().to_rfc3339();
                let _ = db.upsert_download(&db_rec);
                on_progress(DownloadProgress {
                    download_id: download_id.clone(),
                    file_name: file_name.clone(),
                    bytes_downloaded: downloaded,
                    total_bytes,
                    percent: total_bytes.map(|t| if t > 0 { (downloaded as f32 / t as f32) * 100.0 } else { 0.0 }),
                    status: DownloadStatus::Paused,
                    error_message: None,
                });
                return Err(ForgeError::Cancelled);
            }

            let chunk = match chunk_res {
                Ok(c) => c,
                Err(_) => {
                    interrupted = true;
                    break;
                }
            };

            file.write_all(&chunk).await?;
            downloaded += chunk.len() as u64;

            if downloaded.saturating_sub(last_report_bytes) >= 512 * 1024 {
                last_report_bytes = downloaded;
                db_rec.bytes_downloaded = downloaded;
                db_rec.total_bytes = total_bytes;
                db_rec.updated_at = Utc::now().to_rfc3339();
                let _ = db.upsert_download(&db_rec);
                on_progress(DownloadProgress {
                    download_id: download_id.clone(),
                    file_name: file_name.clone(),
                    bytes_downloaded: downloaded,
                    total_bytes,
                    percent: total_bytes.map(|t| if t > 0 { (downloaded as f32 / t as f32) * 100.0 } else { 0.0 }),
                    status: DownloadStatus::Downloading,
                    error_message: None,
                });
            }
        }

        file.flush().await?;
        drop(file);

        if interrupted {
            attempt += 1;
            if attempt > MAX_RETRIES {
                db_rec.status = DownloadStatus::Failed.as_str().to_string();
                db_rec.error_message = Some("Stream interrupted too many times".to_string());
                db_rec.updated_at = Utc::now().to_rfc3339();
                let _ = db.upsert_download(&db_rec);
                return Err(ForgeError::Download("Download interrupted; resume supported from .part file".to_string()));
            }
            tokio::time::sleep(Duration::from_secs(2u64.pow(attempt))).await;
            continue;
        }
        break;
    }

    on_progress(DownloadProgress {
        download_id: download_id.clone(),
        file_name: file_name.clone(),
        bytes_downloaded: downloaded,
        total_bytes,
        percent: Some(100.0),
        status: DownloadStatus::Verifying,
        error_message: None,
    });

    let actual_sha = verify_downloaded_file(&part_path, expected_sha256)?;
    fs::rename(&part_path, &dest_path).await?;

    db_rec.bytes_downloaded = downloaded;
    db_rec.total_bytes = Some(downloaded);
    db_rec.status = DownloadStatus::Completed.as_str().to_string();
    db_rec.updated_at = Utc::now().to_rfc3339();
    db.upsert_download(&db_rec)?;

    let record = register_downloaded_model(
        db,
        &dest_path,
        &file_name,
        url.as_str(),
        actual_sha,
        hw,
        context_length,
        low_memory_mode,
    )?;

    on_progress(DownloadProgress {
        download_id,
        file_name,
        bytes_downloaded: downloaded,
        total_bytes: Some(downloaded),
        percent: Some(100.0),
        status: DownloadStatus::Completed,
        error_message: None,
    });

    Ok(record)
}
