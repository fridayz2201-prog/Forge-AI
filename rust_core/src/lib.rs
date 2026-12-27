//! FORGE AI core library — offline-first local LLM workstation for Android ARM64.

pub mod android;
pub mod benchmark;
pub mod config;
pub mod download;
pub mod error;
pub mod hardware;
pub mod model;
pub mod runtime;
pub mod security;
pub mod storage;

use crate::benchmark::metrics::{build_benchmark_record, DEFAULT_BENCHMARK_PROMPT};
use crate::config::AppSettings;
use crate::download::manager::download_model_https;
use crate::download::progress::{DownloadControl, DownloadProgress};
use crate::error::{ForgeError, ForgeResult};
use crate::hardware::detection::HardwareInfo;
use crate::hardware::resources::ResourceSnapshot;
use crate::model::compatibility::evaluate_compatibility;
use crate::model::importer::import_local_file;
use crate::model::metadata::{CompatibilityReport, ModelRecord};
use crate::model::registry;
use crate::runtime::engine::{GenerationOutput, GenerationParams, InferenceEngine, LoadConfig};
use crate::runtime::inference::format_chat_prompt;
use crate::runtime::llama::LlamaCppEngine;
use crate::runtime::memory::MemoryGuard;
use crate::storage::database::{
    ActivityRecord, BenchmarkRecord, ConversationRecord, DownloadRecord, ForgeDatabase,
    MessageRecord,
};
use crate::storage::manager::{cleanup_temp_files, summarize_storage, StorageSummary};
use chrono::Utc;
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Instant;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DashboardSnapshot {
    pub installed_model_count: usize,
    pub loaded_model_id: Option<String>,
    pub loaded_model_name: Option<String>,
    pub inference_backend_available: bool,
    pub inference_status: String,
    pub hardware: HardwareInfo,
    pub resources: ResourceSnapshot,
    pub storage: StorageSummary,
    pub recent_activity: Vec<ActivityRecord>,
}

/// Primary thread-safe facade coordinating database, hardware checks, downloads, and inference.
pub struct ForgeCore {
    pub data_dir: PathBuf,
    pub models_dir: PathBuf,
    pub db: Arc<ForgeDatabase>,
    pub engine: Mutex<Box<dyn InferenceEngine>>,
    pub memory_guard: Mutex<MemoryGuard>,
    pub inference_cancel: Arc<AtomicBool>,
    pub active_download_control: Mutex<Option<DownloadControl>>,
    pub android_version: String,
    pub device_model: String,
    pub inference_status: Mutex<String>,
}

impl ForgeCore {
    pub fn initialize(data_dir: &Path, android_version: &str, device_model: &str) -> ForgeResult<Self> {
        std::fs::create_dir_all(data_dir)?;
        let models_dir = data_dir.join("models");
        std::fs::create_dir_all(&models_dir)?;
        let db = Arc::new(ForgeDatabase::open(&data_dir.join("forge_ai.db"))?);
        db.reset_all_runtime_statuses()?;

        let engine: Box<dyn InferenceEngine> = Box::new(LlamaCppEngine::new());
        let backend_note = if engine.is_backend_available() {
            "Ready (Idle)".to_string()
        } else {
            "Backend not linked (build with llama.cpp)".to_string()
        };

        Ok(Self {
            data_dir: data_dir.to_path_buf(),
            models_dir,
            db,
            engine: Mutex::new(engine),
            memory_guard: Mutex::new(MemoryGuard::new()),
            inference_cancel: Arc::new(AtomicBool::new(false)),
            active_download_control: Mutex::new(None),
            android_version: android_version.to_string(),
            device_model: device_model.to_string(),
            inference_status: Mutex::new(backend_note),
        })
    }

    pub fn hardware_info(&self) -> HardwareInfo {
        HardwareInfo::detect(&self.models_dir, &self.android_version, &self.device_model)
    }

    pub fn dashboard(&self) -> ForgeResult<DashboardSnapshot> {
        let hw = self.hardware_info();
        let resources = ResourceSnapshot::capture(&self.models_dir);
        let storage = summarize_storage(&self.db, &self.models_dir)?;
        let recent_activity = self.db.list_activity(12)?;
        let guard = self.memory_guard.lock();
        let backend_avail = self.engine.lock().is_backend_available();
        let status = self.inference_status.lock().clone();

        Ok(DashboardSnapshot {
            installed_model_count: storage.model_count,
            loaded_model_id: guard.loaded_model_id.clone(),
            loaded_model_name: guard.loaded_model_name.clone(),
            inference_backend_available: backend_avail,
            inference_status: status,
            hardware: hw,
            resources,
            storage,
            recent_activity,
        })
    }

    pub fn list_models(
        &self,
        search: Option<&str>,
        format_filter: Option<&str>,
        sort_by: Option<&str>,
    ) -> ForgeResult<Vec<ModelRecord>> {
        registry::query_models(&self.db, search, format_filter, sort_by)
    }

    pub fn check_model_compatibility(&self, model_id: &str) -> ForgeResult<CompatibilityReport> {
        let model = self
            .db
            .get_model(model_id)?
            .ok_or_else(|| ForgeError::NotFound(model_id.to_string()))?;
        let settings = self.db.load_settings()?;
        let hw = self.hardware_info();
        Ok(evaluate_compatibility(
            &model.format,
            model.file_size_bytes,
            model.parameter_hint_b,
            settings.effective_context_length(),
            hw.safe_model_budget_mb,
            settings.low_memory_mode,
        ))
    }

    pub fn import_model_file(
        &self,
        source_path: &Path,
        display_name: &str,
        cancel_flag: Option<&AtomicBool>,
        on_progress: impl FnMut(u64, u64),
    ) -> ForgeResult<ModelRecord> {
        let settings = self.db.load_settings()?;
        let hw = self.hardware_info();
        import_local_file(
            &self.db,
            source_path,
            display_name,
            &self.models_dir,
            &hw,
            settings.effective_context_length(),
            settings.low_memory_mode,
            cancel_flag,
            on_progress,
        )
    }

    pub async fn download_model(
        &self,
        url: &str,
        preferred_name: Option<&str>,
        expected_sha256: Option<&str>,
        on_progress: impl FnMut(DownloadProgress),
    ) -> ForgeResult<ModelRecord> {
        let settings = self.db.load_settings()?;
        let hw = self.hardware_info();
        let control = DownloadControl::new();
        *self.active_download_control.lock() = Some(control.clone());
        let res = download_model_https(
            &self.db,
            url,
            preferred_name,
            expected_sha256,
            &self.models_dir,
            &hw,
            settings.effective_context_length(),
            settings.low_memory_mode,
            control,
            on_progress,
        )
        .await;
        *self.active_download_control.lock() = None;
        res
    }

    pub fn pause_active_download(&self) {
        if let Some(ctrl) = self.active_download_control.lock().as_ref() {
            ctrl.request_pause();
        }
    }

    pub fn cancel_active_download(&self) {
        if let Some(ctrl) = self.active_download_control.lock().as_ref() {
            ctrl.request_cancel();
        }
    }

    pub fn load_model(&self, model_id: &str, user_confirmed_risk: bool) -> ForgeResult<CompatibilityReport> {
        let model = self
            .db
            .get_model(model_id)?
            .ok_or_else(|| ForgeError::NotFound(model_id.to_string()))?;
        let settings = self.db.load_settings()?;
        let hw = self.hardware_info();

        let report = self.memory_guard.lock().preflight_check(
            &model,
            settings.effective_context_length(),
            hw.safe_model_budget_mb,
            settings.low_memory_mode,
            user_confirmed_risk,
        )?;

        // Always enforce single-model lock: unload any previously loaded model first.
        self.unload_model();

        *self.inference_status.lock() = format!("Loading {}...", model.name);
        let cfg = LoadConfig {
            context_length: settings.effective_context_length(),
            threads: settings.effective_threads(),
            use_mmap: true,
            use_mlock: false, // Safer on 8GB Android to allow OS paging if needed.
            gpu_layers: if settings.enable_gpu_experimental && hw.gpu_acceleration_verified {
                8
            } else {
                0
            },
        };

        let started = Instant::now();
        let load_res = self.engine.lock().load_model(Path::new(&model.file_path), &cfg);
        match load_res {
            Ok(()) => {
                let load_ms = started.elapsed().as_millis() as u64;
                self.memory_guard
                    .lock()
                    .mark_loaded(model.id.clone(), model.name.clone(), load_ms);
                self.db
                    .update_model_runtime_status(&model.id, "Loaded", true)?;
                self.db
                    .log_activity("runtime", &format!("Loaded '{}' in {load_ms} ms", model.name))?;
                *self.inference_status.lock() = format!("Loaded: {} (Idle)", model.name);
                Ok(report)
            }
            Err(e) => {
                *self.inference_status.lock() = format!("Load failed: {e}");
                Err(e)
            }
        }
    }

    pub fn unload_model(&self) {
        self.inference_cancel.store(true, Ordering::Relaxed);
        self.engine.lock().unload_model();
        if let Some(prev_id) = self.memory_guard.lock().loaded_model_id.clone() {
            let _ = self
                .db
                .update_model_runtime_status(&prev_id, "Unloaded", false);
            let _ = self.db.log_activity("runtime", "Unloaded active model");
        }
        self.memory_guard.lock().mark_unloaded();
        let avail = self.engine.lock().is_backend_available();
        *self.inference_status.lock() = if avail {
            "Ready (Idle)".to_string()
        } else {
            "Backend not linked (build with llama.cpp)".to_string()
        };
    }

    /// Called on Android `onTrimMemory` or periodic idle check.
    /// Only unload on TRIM_MEMORY_COMPLETE (80) — never on UI_HIDDEN (20),
    /// BACKGROUND (40), or MIUI's eager RUNNING_CRITICAL (15) notices.
    pub fn handle_memory_pressure(&self, level: i32) {
        if level >= 80 {
            self.unload_model();
            let _ = self
                .db
                .log_activity("memory", &format!("Auto-unloaded model due to critical OS memory trim ({level})"));
        }
    }

    pub fn check_idle_auto_unload(&self) -> ForgeResult<bool> {
        let settings = self.db.load_settings()?;
        let should = self
            .memory_guard
            .lock()
            .should_auto_unload(settings.idle_unload_seconds);
        if should {
            self.unload_model();
            self.db
                .log_activity("memory", "Auto-unloaded idle model to free RAM")?;
            return Ok(true);
        }
        Ok(false)
    }

    pub fn stop_generation(&self) {
        self.inference_cancel.store(true, Ordering::Relaxed);
    }

    pub fn prefill_chat_draft(&self, conversation_id: &str, draft_text: &str) -> ForgeResult<bool> {
        if draft_text.trim().len() < 4 {
            return Ok(false);
        }
        let mut engine = match self.engine.try_lock() {
            Some(g) => g,
            None => return Ok(false),
        };
        if !engine.is_loaded() {
            return Ok(false);
        }
        let settings = self.db.load_settings()?;
        let history = self.db.list_messages(conversation_id)?;
        let conv = self
            .db
            .list_conversations()?
            .into_iter()
            .find(|c| c.id == conversation_id);
        let sys_prompt = conv
            .as_ref()
            .map(|c| c.system_prompt.clone())
            .unwrap_or(settings.default_system_prompt);
        let prompt = format_chat_prompt(&sys_prompt, &history, draft_text);
        engine.prefill_prompt(&prompt)
    }

    pub fn generate_chat_reply(
        &self,
        conversation_id: &str,
        user_message: &str,
        mut on_token: impl FnMut(&str),
    ) -> ForgeResult<MessageRecord> {
        let settings = self.db.load_settings()?;
        let history = self.db.list_messages(conversation_id)?;
        let conv = self
            .db
            .list_conversations()?
            .into_iter()
            .find(|c| c.id == conversation_id);
        let sys_prompt = conv
            .as_ref()
            .map(|c| c.system_prompt.clone())
            .unwrap_or(settings.default_system_prompt.clone());

        let user_rec = MessageRecord {
            id: Uuid::new_v4().to_string(),
            conversation_id: conversation_id.to_string(),
            role: "user".to_string(),
            content: user_message.to_string(),
            tokens_generated: None,
            duration_ms: None,
            created_at: Utc::now().to_rfc3339(),
        };
        self.db.add_message(&user_rec)?;

        let prompt = format_chat_prompt(&sys_prompt, &history, user_message);
        self.inference_cancel.store(false, Ordering::Relaxed);
        *self.inference_status.lock() = "Generating...".to_string();

        let params = GenerationParams {
            prompt,
            temperature: settings.temperature,
            max_tokens: settings.max_gen_tokens,
            top_p: 0.9,
            repeat_penalty: 1.1,
        };

        let gen_res: ForgeResult<GenerationOutput> = self
            .engine
            .lock()
            .generate_streaming(&params, &self.inference_cancel, &mut on_token);

        self.memory_guard.lock().touch();
        *self.inference_status.lock() = match self.memory_guard.lock().loaded_model_name.as_deref() {
            Some(name) => format!("Loaded: {name} (Idle)"),
            None => "Ready (Idle)".to_string(),
        };

        let output = gen_res?;
        let conv_exists = self
            .db
            .list_conversations()?
            .iter()
            .any(|c| c.id == conversation_id);
        let assistant_rec = MessageRecord {
            id: Uuid::new_v4().to_string(),
            conversation_id: conversation_id.to_string(),
            role: "assistant".to_string(),
            content: output.text,
            tokens_generated: Some(output.tokens_generated),
            duration_ms: Some(output.total_duration_ms),
            created_at: Utc::now().to_rfc3339(),
        };
        if conv_exists && !output.cancelled {
            self.db.add_message(&assistant_rec)?;
        }
        Ok(assistant_rec)
    }

    pub fn run_benchmark(&self, max_tokens: u32) -> ForgeResult<BenchmarkRecord> {
        let (model_id, model_name, load_time_ms) = {
            let g = self.memory_guard.lock();
            (
                g.loaded_model_id
                    .clone()
                    .ok_or_else(|| ForgeError::Runtime("Load a GGUF model first".to_string()))?,
                g.loaded_model_name.clone().unwrap_or_else(|| "Model".to_string()),
                g.last_load_time_ms,
            )
        };
        let settings = self.db.load_settings()?;
        self.inference_cancel.store(false, Ordering::Relaxed);
        let params = GenerationParams {
            prompt: DEFAULT_BENCHMARK_PROMPT.to_string(),
            temperature: 0.2,
            max_tokens: max_tokens.clamp(16, 256),
            top_p: 0.9,
            repeat_penalty: 1.05,
        };
        let mut noop = |_tok: &str| {};
        let out = self
            .engine
            .lock()
            .generate_streaming(&params, &self.inference_cancel, &mut noop)?;

        let rec = build_benchmark_record(
            &model_id,
            &model_name,
            load_time_ms,
            settings.effective_threads(),
            settings.effective_context_length(),
            &out,
        );
        self.db.insert_benchmark(&rec)?;
        self.db.log_activity(
            "benchmark",
            &format!("Benchmarked '{}': {:.2} tok/s", model_name, rec.tokens_per_second),
        )?;
        Ok(rec)
    }

    pub fn list_downloads(&self) -> ForgeResult<Vec<DownloadRecord>> {
        self.db.list_downloads()
    }

    pub fn cleanup_storage(&self) -> ForgeResult<u64> {
        let freed = cleanup_temp_files(&self.models_dir)?;
        self.db
            .log_activity("storage", &format!("Cleaned {} bytes of temp files", freed))?;
        Ok(freed)
    }

    pub fn get_settings(&self) -> ForgeResult<AppSettings> {
        self.db.load_settings()
    }

    pub fn update_settings(&self, settings: &AppSettings) -> ForgeResult<()> {
        self.db.save_settings(settings)?;
        self.db.log_activity("settings", "Updated application settings")?;
        Ok(())
    }

    pub fn export_settings_json(&self) -> ForgeResult<String> {
        let settings = self.db.load_settings()?;
        Ok(serde_json::to_string_pretty(&settings)?)
    }

    pub fn export_conversation_markdown(&self, conversation_id: &str) -> ForgeResult<String> {
        let msgs = self.db.list_messages(conversation_id)?;
        let mut out = String::from("# FORGE AI Conversation Export\n\n");
        for m in msgs {
            out.push_str(&format!("**{}:**\n{}\n\n", m.role.to_ascii_uppercase(), m.content));
        }
        Ok(out)
    }
}
