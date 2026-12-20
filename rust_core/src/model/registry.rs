//! Model library registry: search, sort, filter, rename, delete, and metadata export.

use crate::error::{ForgeError, ForgeResult};
use crate::model::metadata::ModelRecord;
use crate::security::validation::ensure_within_dir;
use crate::storage::database::ForgeDatabase;
use std::fs;
use std::path::Path;

pub fn query_models(
    db: &ForgeDatabase,
    search: Option<&str>,
    format_filter: Option<&str>,
    sort_by: Option<&str>,
) -> ForgeResult<Vec<ModelRecord>> {
    let mut models = db.list_models()?;

    if let Some(q) = search.map(str::trim).filter(|s| !s.is_empty()) {
        let lower = q.to_ascii_lowercase();
        models.retain(|m| {
            m.name.to_ascii_lowercase().contains(&lower)
                || m.quantization.to_ascii_lowercase().contains(&lower)
                || m.architecture
                    .as_deref()
                    .unwrap_or("")
                    .to_ascii_lowercase()
                    .contains(&lower)
        });
    }

    if let Some(fmt) = format_filter.map(str::trim).filter(|s| !s.is_empty() && *s != "All") {
        models.retain(|m| m.format.as_str().eq_ignore_ascii_case(fmt));
    }

    match sort_by.unwrap_or("recent") {
        "name" => models.sort_by(|a, b| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase())),
        "size_asc" => models.sort_by_key(|m| m.file_size_bytes),
        "size_desc" => models.sort_by(|a, b| b.file_size_bytes.cmp(&a.file_size_bytes)),
        "ram_asc" => models.sort_by_key(|m| m.estimated_ram_mb),
        _ => models.sort_by(|a, b| b.last_used_at.cmp(&a.last_used_at).then_with(|| b.created_at.cmp(&a.created_at))),
    }

    Ok(models)
}

pub fn rename_model(db: &ForgeDatabase, id: &str, new_name: &str) -> ForgeResult<()> {
    let trimmed = new_name.trim();
    if trimmed.is_empty() || trimmed.len() > 120 {
        return Err(ForgeError::InvalidInput(
            "Model name must be 1–120 characters".to_string(),
        ));
    }
    if !db.rename_model(id, trimmed)? {
        return Err(ForgeError::NotFound(id.to_string()));
    }
    db.log_activity("library", &format!("Renamed model to '{trimmed}'"))?;
    Ok(())
}

/// Safely deletes a model record and its managed file (only if inside `managed_dir`).
pub fn delete_model(db: &ForgeDatabase, id: &str, managed_dir: &Path) -> ForgeResult<()> {
    let record = db
        .get_model(id)?
        .ok_or_else(|| ForgeError::NotFound(id.to_string()))?;

    let model_path = Path::new(&record.file_path);
    if model_path.exists() {
        // Guard against deleting anything outside the app's managed directory.
        ensure_within_dir(managed_dir, model_path)?;
        fs::remove_file(model_path)?;
    }
    db.delete_model_record(id)?;
    db.log_activity("library", &format!("Deleted model '{}'", record.name))?;
    Ok(())
}

pub fn export_metadata_json(db: &ForgeDatabase) -> ForgeResult<String> {
    let models = db.list_models()?;
    Ok(serde_json::to_string_pretty(&models)?)
}
