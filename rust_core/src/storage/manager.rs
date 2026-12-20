//! Storage manager: disk usage breakdown, duplicate detection, and orphan .part cleanup.

use crate::error::ForgeResult;
use crate::hardware::detection::read_storage_mb;
use crate::model::metadata::ModelRecord;
use crate::storage::database::ForgeDatabase;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::Path;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StorageSummary {
    pub model_dir: String,
    pub total_models_bytes: u64,
    pub temp_part_bytes: u64,
    pub free_disk_mb: u64,
    pub total_disk_mb: u64,
    pub model_count: usize,
    pub duplicate_groups: Vec<DuplicateGroup>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DuplicateGroup {
    pub sha256: String,
    pub model_ids: Vec<String>,
    pub model_names: Vec<String>,
    pub wasted_bytes: u64,
}

pub fn summarize_storage(db: &ForgeDatabase, model_dir: &Path) -> ForgeResult<StorageSummary> {
    let models = db.list_models()?;
    let total_models_bytes: u64 = models.iter().map(|m| m.file_size_bytes).sum();
    let temp_part_bytes = compute_part_files_bytes(model_dir);
    let (total_disk_mb, free_disk_mb) = read_storage_mb(model_dir);
    let duplicate_groups = find_duplicates(&models);

    Ok(StorageSummary {
        model_dir: model_dir.to_string_lossy().to_string(),
        total_models_bytes,
        temp_part_bytes,
        free_disk_mb,
        total_disk_mb,
        model_count: models.len(),
        duplicate_groups,
    })
}

pub fn find_duplicates(models: &[ModelRecord]) -> Vec<DuplicateGroup> {
    let mut by_hash: HashMap<&str, Vec<&ModelRecord>> = HashMap::new();
    for m in models {
        if !m.sha256.is_empty() {
            by_hash.entry(m.sha256.as_str()).or_default().push(m);
        }
    }

    by_hash
        .into_iter()
        .filter(|(_, group)| group.len() > 1)
        .map(|(sha, group)| {
            let single_size = group[0].file_size_bytes;
            let wasted_bytes = single_size * (group.len() as u64 - 1);
            DuplicateGroup {
                sha256: sha.to_string(),
                model_ids: group.iter().map(|m| m.id.clone()).collect(),
                model_names: group.iter().map(|m| m.name.clone()).collect(),
                wasted_bytes,
            }
        })
        .collect()
}

fn compute_part_files_bytes(dir: &Path) -> u64 {
    let entries = match std::fs::read_dir(dir) {
        Ok(e) => e,
        Err(_) => return 0,
    };
    let mut total = 0u64;
    for entry in entries.flatten() {
        let p = entry.path();
        if p.extension().and_then(|s| s.to_str()) == Some("part") {
            if let Ok(meta) = p.metadata() {
                total += meta.len();
            }
        }
    }
    total
}

/// Removes orphaned `.part` temporary files left behind after cancelled imports/downloads.
pub fn cleanup_temp_files(model_dir: &Path) -> ForgeResult<u64> {
    let mut freed = 0u64;
    if !model_dir.exists() {
        return Ok(0);
    }
    for entry in std::fs::read_dir(model_dir)?.flatten() {
        let p = entry.path();
        if p.extension().and_then(|s| s.to_str()) == Some("part") {
            if let Ok(meta) = p.metadata() {
                freed += meta.len();
            }
            let _ = std::fs::remove_file(&p);
        }
    }
    Ok(freed)
}
