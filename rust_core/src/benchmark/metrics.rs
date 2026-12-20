//! Real wall-clock benchmark metrics (never fabricates results).

use crate::hardware::resources::read_process_rss_mb;
use crate::runtime::engine::GenerationOutput;
use crate::storage::database::BenchmarkRecord;
use chrono::Utc;
use uuid::Uuid;

pub const DEFAULT_BENCHMARK_PROMPT: &str =
    "<|im_start|>system\nYou are a helpful assistant.<|im_end|>\n<|im_start|>user\nList three practical ways to save battery on an Android smartphone.<|im_end|>\n<|im_start|>assistant\n";

/// Builds a persisted `BenchmarkRecord` purely from measured runtime output.
pub fn build_benchmark_record(
    model_id: &str,
    model_name: &str,
    load_time_ms: u64,
    threads: u32,
    context_length: u32,
    output: &GenerationOutput,
) -> BenchmarkRecord {
    let gen_secs = (output.total_duration_ms.saturating_sub(output.ttft_ms)) as f64 / 1000.0;
    let tokens_per_second = if gen_secs > 0.0 && output.tokens_generated > 0 {
        output.tokens_generated as f64 / gen_secs
    } else if output.total_duration_ms > 0 && output.tokens_generated > 0 {
        output.tokens_generated as f64 / (output.total_duration_ms as f64 / 1000.0)
    } else {
        0.0
    };

    BenchmarkRecord {
        id: Uuid::new_v4().to_string(),
        model_id: model_id.to_string(),
        model_name: model_name.to_string(),
        load_time_ms,
        ttft_ms: output.ttft_ms,
        tokens_generated: output.tokens_generated,
        tokens_per_second: (tokens_per_second * 100.0).round() / 100.0,
        total_duration_ms: output.total_duration_ms,
        approx_rss_mb: read_process_rss_mb(),
        threads,
        context_length,
        created_at: Utc::now().to_rfc3339(),
    }
}
