//! Safe model importer: streams file copies without touching or deleting the user's original file,
//! verifies format & integrity, detects duplicates, supports cancellation and recovery.

use crate::error::{ForgeError, ForgeResult};
use crate::hardware::detection::HardwareInfo;
use crate::model::compatibility::evaluate_compatibility;
use crate::model::detector::detect_model_file;
use crate::model::metadata::ModelRecord;
use crate::security::validation::{
    is_forbidden_executable_ext, safe_join_inside, sanitize_filename, sha256_file,
    MAX_MODEL_FILE_BYTES,
};
use crate::storage::database::ForgeDatabase;
use chrono::Utc;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use uuid::Uuid;

/// Copies a local file into the app's managed model directory and registers it in SQLite.
/// Never deletes or moves the source file.
pub fn import_local_file<F>(
    db: &ForgeDatabase,
    source_path: &Path,
    display_name: &str,
    managed_models_dir: &Path,
    hw: &HardwareInfo,
    context_length: u32,
    low_memory_mode: bool,
    cancel_flag: Option<&AtomicBool>,
    mut on_progress: F,
) -> ForgeResult<ModelRecord>
where
    F: FnMut(u64, u64),
{
    if !source_path.exists() {
        return Err(ForgeError::NotFound("Selected file does not exist".to_string()));
    }

    let safe_name = sanitize_filename(display_name)?;
    if is_forbidden_executable_ext(&safe_name) {
        return Err(ForgeError::Security(
            "Executable files and scripts cannot be imported as AI models".to_string(),
        ));
    }

    let meta = fs::metadata(source_path)?;
    let total_bytes = meta.len();
    if total_bytes == 0 || total_bytes > MAX_MODEL_FILE_BYTES {
        return Err(ForgeError::InvalidInput(
            "Model file size is out of permitted range".to_string(),
        ));
    }

    // Check available disk space (require 128 MB spare margin).
    let needed_mb = (total_bytes / (1024 * 1024)) + 128;
    if hw.available_storage_mb > 0 && hw.available_storage_mb < needed_mb {
        return Err(ForgeError::InsufficientStorage(format!(
            "Need ~{needed_mb} MB free storage, only {} MB available",
            hw.available_storage_mb
        )));
    }

    // Detect binary format before spending time copying gigabytes.
    let detected = detect_model_file(source_path)?;

    // Compute SHA-256 and detect duplicates before copying.
    let sha256 = sha256_file(source_path)?;
    if let Some(existing) = db.find_model_by_sha256(&sha256)? {
        return Err(ForgeError::InvalidInput(format!(
            "Duplicate model already imported as '{}'",
            existing.name
        )));
    }

    fs::create_dir_all(managed_models_dir)?;
    let model_id = Uuid::new_v4().to_string();
    let dest_file_name = format!("{}_{}", &model_id[..8], safe_name);
    let dest_path = safe_join_inside(managed_models_dir, &dest_file_name)?;
    let part_path = safe_join_inside(managed_models_dir, &format!("{dest_file_name}.part"))?;

    // Stream copy in 256 KB chunks to stay memory-light on Poco X3 NFC.
    let mut reader = File::open(source_path)?;
    let mut writer = File::create(&part_path)?;
    let mut buf = vec![0u8; 256 * 1024];
    let mut copied = 0u64;

    loop {
        if cancel_flag
            .map(|f| f.load(Ordering::Relaxed))
            .unwrap_or(false)
        {
            drop(writer);
            let _ = fs::remove_file(&part_path);
            return Err(ForgeError::Cancelled);
        }
        let n = reader.read(&mut buf)?;
        if n == 0 {
            break;
        }
        writer.write_all(&buf[..n])?;
        copied += n as u64;
        on_progress(copied, total_bytes);
    }
    writer.sync_all()?;
    drop(writer);

    // Atomically promote temp .part file to final destination.
    fs::rename(&part_path, &dest_path)?;

    let report = evaluate_compatibility(
        &detected.format,
        total_bytes,
        detected.parameter_hint_b,
        context_length,
        hw.safe_model_budget_mb,
        low_memory_mode,
    );

    let record = ModelRecord {
        id: model_id,
        name: safe_name,
        file_path: dest_path.to_string_lossy().to_string(),
        format: detected.format,
        file_size_bytes: total_bytes,
        sha256,
        quantization: detected.quantization,
        architecture: detected.architecture,
        parameter_hint_b: detected.parameter_hint_b,
        gguf_version: detected.gguf_version,
        import_source: "SAF Local Import".to_string(),
        compatibility_status: report.level.as_str().to_string(),
        estimated_ram_mb: report.estimated_ram_mb,
        runtime_status: "Unloaded".to_string(),
        last_used_at: None,
        created_at: Utc::now().to_rfc3339(),
    };

    db.upsert_model(&record)?;
    db.log_activity("import", &format!("Imported model '{}'", record.name))?;
    Ok(record)
}

/// Registers an already-downloaded file inside the managed model directory.
pub fn register_downloaded_model(
    db: &ForgeDatabase,
    file_path: &Path,
    display_name: &str,
    source_url: &str,
    sha256: String,
    hw: &HardwareInfo,
    context_length: u32,
    low_memory_mode: bool,
) -> ForgeResult<ModelRecord> {
    let detected = detect_model_file(file_path)?;
    let size = fs::metadata(file_path)?.len();
    let report = evaluate_compatibility(
        &detected.format,
        size,
        detected.parameter_hint_b,
        context_length,
        hw.safe_model_budget_mb,
        low_memory_mode,
    );

    let record = ModelRecord {
        id: Uuid::new_v4().to_string(),
        name: sanitize_filename(display_name)?,
        file_path: file_path.to_string_lossy().to_string(),
        format: detected.format,
        file_size_bytes: size,
        sha256,
        quantization: detected.quantization,
        architecture: detected.architecture,
        parameter_hint_b: detected.parameter_hint_b,
        gguf_version: detected.gguf_version,
        import_source: source_url.to_string(),
        compatibility_status: report.level.as_str().to_string(),
        estimated_ram_mb: report.estimated_ram_mb,
        runtime_status: "Unloaded".to_string(),
        last_used_at: None,
        created_at: Utc::now().to_rfc3339(),
    };

    db.upsert_model(&record)?;
    db.log_activity("download", &format!("Registered downloaded model '{}'", record.name))?;
    Ok(record)
}
