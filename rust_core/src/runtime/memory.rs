//! Runtime memory guard: single-model load tracking, idle auto-unload policy,
//! and pre-load memory checks for Poco X3 NFC 8GB RAM.

use crate::error::{ForgeError, ForgeResult};
use crate::model::compatibility::evaluate_compatibility;
use crate::model::metadata::{CompatibilityReport, ModelRecord};
use std::time::{Duration, Instant};

pub struct MemoryGuard {
    pub last_activity: Instant,
    pub loaded_model_id: Option<String>,
    pub loaded_model_name: Option<String>,
    pub last_load_time_ms: u64,
}

impl Default for MemoryGuard {
    fn default() -> Self {
        Self::new()
    }
}

impl MemoryGuard {
    pub fn new() -> Self {
        Self {
            last_activity: Instant::now(),
            loaded_model_id: None,
            loaded_model_name: None,
            last_load_time_ms: 0,
        }
    }

    pub fn preflight_check(
        &self,
        model: &ModelRecord,
        context_length: u32,
        safe_budget_mb: u64,
        low_memory_mode: bool,
        user_confirmed_risk: bool,
    ) -> ForgeResult<CompatibilityReport> {
        let report = evaluate_compatibility(
            &model.format,
            model.file_size_bytes,
            model.parameter_hint_b,
            context_length,
            safe_budget_mb,
            low_memory_mode,
        );

        if !report.can_load {
            return Err(ForgeError::UnsupportedFormat(report.reason));
        }
        if report.requires_confirmation && !user_confirmed_risk {
            return Err(ForgeError::InsufficientMemory(format!(
                "CONFIRM_REQUIRED: {}",
                report.reason
            )));
        }
        Ok(report)
    }

    pub fn mark_loaded(&mut self, model_id: String, model_name: String, load_time_ms: u64) {
        self.loaded_model_id = Some(model_id);
        self.loaded_model_name = Some(model_name);
        self.last_load_time_ms = load_time_ms;
        self.last_activity = Instant::now();
    }

    pub fn touch(&mut self) {
        self.last_activity = Instant::now();
    }

    pub fn mark_unloaded(&mut self) {
        self.loaded_model_id = None;
        self.loaded_model_name = None;
        self.last_load_time_ms = 0;
    }

    pub fn should_auto_unload(&self, idle_timeout_secs: u64) -> bool {
        if self.loaded_model_id.is_none() || idle_timeout_secs == 0 {
            return false;
        }
        self.last_activity.elapsed() >= Duration::from_secs(idle_timeout_secs)
    }
}
