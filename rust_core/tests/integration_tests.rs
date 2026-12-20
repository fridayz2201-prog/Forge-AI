//! Real unit and integration tests for FORGE AI core.
//! Run with: `cargo test` inside `rust_core/`.

use forge_core::config::AppSettings;
use forge_core::download::manager::{
    normalize_model_url, parse_content_range_total, resume_offset_for_part,
};
use forge_core::hardware::detection::{compute_safe_budget_mb, parse_meminfo_str};
use forge_core::model::compatibility::{estimate_required_ram_mb, evaluate_compatibility};
use forge_core::model::detector::detect_model_file;
use forge_core::model::metadata::{CompatibilityLevel, ModelFormat};
use forge_core::model::registry;
use forge_core::runtime::memory::MemoryGuard;
use forge_core::security::validation::{
    is_forbidden_executable_ext, safe_join_inside, sanitize_filename, sha256_file,
    validate_download_url, verify_sha256,
};
use forge_core::storage::database::ForgeDatabase;
use forge_core::storage::manager::find_duplicates;
use forge_core::ForgeCore;
use std::io::Write;
use tempfile::TempDir;

fn write_fake_gguf(dir: &TempDir, name: &str, arch: &str, pad_bytes: usize) -> std::path::PathBuf {
    let path = dir.path().join(name);
    let mut f = std::fs::File::create(&path).unwrap();
    // Magic + version 3 + tensor_count 1 + kv_count 1
    f.write_all(b"GGUF").unwrap();
    f.write_all(&3u32.to_le_bytes()).unwrap();
    f.write_all(&1u64.to_le_bytes()).unwrap();
    f.write_all(&1u64.to_le_bytes()).unwrap();
    // KV: general.architecture = arch
    let key = b"general.architecture";
    f.write_all(&(key.len() as u64).to_le_bytes()).unwrap();
    f.write_all(key).unwrap();
    f.write_all(&8u32.to_le_bytes()).unwrap(); // string type
    f.write_all(&(arch.len() as u64).to_le_bytes()).unwrap();
    f.write_all(arch.as_bytes()).unwrap();
    f.write_all(&vec![0u8; pad_bytes]).unwrap();
    path
}

#[test]
fn detects_valid_gguf_and_architecture() {
    let dir = TempDir::new().unwrap();
    let p = write_fake_gguf(&dir, "qwen2.5-1.5b-instruct-q4_k_m.gguf", "qwen2", 64);
    let info = detect_model_file(&p).unwrap();
    assert_eq!(info.format, ModelFormat::Gguf);
    assert_eq!(info.gguf_version, Some(3));
    assert_eq!(info.architecture.as_deref(), Some("qwen2"));
    assert_eq!(info.quantization, "Q4_K_M");
    assert_eq!(info.parameter_hint_b, Some(1.5));
    assert!(info.inference_supported);
}

#[test]
fn detects_safetensors_as_unsupported_for_inference() {
    let dir = TempDir::new().unwrap();
    let p = dir.path().join("model.safetensors");
    let header = br#"{"__metadata__":{"format":"pt"}}"#;
    let mut f = std::fs::File::create(&p).unwrap();
    f.write_all(&(header.len() as u64).to_le_bytes()).unwrap();
    f.write_all(header).unwrap();
    f.write_all(&[0u8; 64]).unwrap();

    let info = detect_model_file(&p).unwrap();
    assert_eq!(info.format, ModelFormat::Safetensors);
    assert!(!info.inference_supported);
}

#[test]
fn rejects_invalid_and_executable_files() {
    let dir = TempDir::new().unwrap();
    let tiny = dir.path().join("bad.gguf");
    std::fs::write(&tiny, b"nope").unwrap();
    assert!(detect_model_file(&tiny).is_err());

    let random = dir.path().join("notes.txt");
    std::fs::write(&random, b"hello world this is not a model file at all").unwrap();
    assert!(detect_model_file(&random).is_err());

    assert!(is_forbidden_executable_ext("malware.apk"));
    assert!(is_forbidden_executable_ext("install.sh"));
    assert!(!is_forbidden_executable_ext("tinyllama-1.1b-q4_k_m.gguf"));
}

#[test]
fn blocks_path_traversal_and_non_https_urls() {
    let dir = TempDir::new().unwrap();
    assert!(safe_join_inside(dir.path(), "../secret.db").is_err());
    assert!(safe_join_inside(dir.path(), "/etc/passwd").is_err());
    assert!(safe_join_inside(dir.path(), "sub/../../escape.gguf").is_err());
    assert!(safe_join_inside(dir.path(), "good_model.gguf").is_ok());

    assert_eq!(sanitize_filename("../../evil?.gguf").unwrap(), "evil_.gguf");

    assert!(validate_download_url("http://example.com/model.gguf").is_err());
    assert!(validate_download_url("https://user:pass@example.com/model.gguf").is_err());
    assert!(validate_download_url("https://huggingface.co/org/repo/resolve/main/m.gguf").is_ok());
    assert_eq!(
        normalize_model_url("https://huggingface.co/a/b/blob/main/m.gguf"),
        "https://huggingface.co/a/b/resolve/main/m.gguf"
    );
}

#[test]
fn verifies_sha256_integrity() {
    let dir = TempDir::new().unwrap();
    let p = dir.path().join("integrity.bin");
    std::fs::write(&p, b"forge-ai-integrity-test").unwrap();
    let digest = sha256_file(&p).unwrap();
    assert!(verify_sha256(&p, &digest).unwrap());
    assert!(!verify_sha256(&p, &"0".repeat(64)).unwrap());
}

#[test]
fn checks_download_resume_offset_and_content_range() {
    let dir = TempDir::new().unwrap();
    let part = dir.path().join("model.gguf.part");
    std::fs::write(&part, vec![1u8; 4096]).unwrap();
    assert_eq!(resume_offset_for_part(&part), 4096);
    assert_eq!(parse_content_range_total("bytes 4096-8191/10000"), Some(10_000));
    assert_eq!(parse_content_range_total("bytes 0-99/*"), None);
}

#[test]
fn estimates_ram_and_compatibility_for_poco_x3() {
    let (total, avail) = parse_meminfo_str(
        "MemTotal:        7900000 kB\nMemFree:         2100000 kB\nMemAvailable:    4800000 kB\n",
    );
    assert_eq!(total, 7714);
    assert_eq!(avail, 4687);
    let budget = compute_safe_budget_mb(total, avail);
    assert_eq!(budget, 4687 - 512);

    // Small 1.5B Q4 (~1 GB) should be Optimal or Compatible
    let small = evaluate_compatibility(&ModelFormat::Gguf, 1_000_000_000, Some(1.5), 2048, budget, false);
    assert!(matches!(small.level, CompatibilityLevel::Optimal | CompatibilityLevel::Compatible));
    assert!(!small.requires_confirmation);

    // 7B Q4 (~4.5 GB) should be High Risk and require confirmation
    let large = evaluate_compatibility(&ModelFormat::Gguf, 4_500_000_000, Some(7.0), 2048, budget, false);
    assert_eq!(large.level, CompatibilityLevel::HighRisk);
    assert!(large.requires_confirmation);

    // Low-memory mode reduces compute buffer estimate
    let est_normal = estimate_required_ram_mb(1_000_000_000, 2048, Some(1.5), false);
    let est_low = estimate_required_ram_mb(1_000_000_000, 1024, Some(1.5), true);
    assert!(est_low < est_normal);
}

#[test]
fn validates_settings_rejects_invalid_values() {
    let mut s = AppSettings::default();
    assert!(s.validate().is_ok());

    s.cpu_threads = 0;
    assert!(s.validate().is_err());

    s.cpu_threads = 4;
    s.low_memory_mode = true;
    s.context_length = 4096;
    assert!(s.validate().is_err());

    s.context_length = 1024;
    s.temperature = 3.5;
    assert!(s.validate().is_err());

    s.temperature = 0.7;
    s.download_dir = "../escape".to_string();
    assert!(s.validate().is_err());
}

#[test]
fn db_crud_duplicate_detection_and_offline_core() {
    let dir = TempDir::new().unwrap();
    let core = ForgeCore::initialize(dir.path(), "12", "POCO X3 NFC").unwrap();

    // Import valid GGUF offline
    let src = write_fake_gguf(&dir, "smollm-0.5b-q4_k_m.gguf", "llama", 2048);
    let rec = core
        .import_model_file(&src, "smollm-0.5b-q4_k_m.gguf", None, |_, _| {})
        .unwrap();
    assert_eq!(rec.format, ModelFormat::Gguf);

    // Duplicate import is blocked
    let dup_err = core.import_model_file(&src, "copy.gguf", None, |_, _| {});
    assert!(dup_err.is_err());

    // Search & rename
    let found = core.list_models(Some("smollm"), Some("GGUF"), Some("name")).unwrap();
    assert_eq!(found.len(), 1);
    registry::rename_model(&core.db, &rec.id, "SmolLM 0.5B").unwrap();
    assert_eq!(core.db.get_model(&rec.id).unwrap().unwrap().name, "SmolLM 0.5B");

    // Duplicate finder helper on synthetic records
    let mut dup_rec = rec.clone();
    dup_rec.id = "dup-id".to_string();
    let groups = find_duplicates(&[rec.clone(), dup_rec]);
    assert_eq!(groups.len(), 1);

    // Memory guard load/unload state tracking
    let mut guard = MemoryGuard::new();
    guard.mark_loaded(rec.id.clone(), rec.name.clone(), 420);
    assert!(guard.loaded_model_id.is_some());
    guard.mark_unloaded();
    assert!(guard.loaded_model_id.is_none());

    // Delete safely
    registry::delete_model(&core.db, &rec.id, &core.models_dir).unwrap();
    assert!(core.list_models(None, None, None).unwrap().is_empty());

    // In-memory DB settings round-trip
    let mem_db = ForgeDatabase::open_in_memory().unwrap();
    let mut s = AppSettings::default();
    s.low_memory_mode = true;
    s.context_length = 1024;
    mem_db.save_settings(&s).unwrap();
    assert!(mem_db.load_settings().unwrap().low_memory_mode);
}
