//! Prompt formatting and inference orchestration (offline chat history -> GGUF prompt).

use crate::storage::database::MessageRecord;

/// Formats conversation history into a clean ChatML-compatible prompt suitable for
/// small instruction-tuned GGUF models (Qwen, SmolLM, Llama, Phi, etc.).
pub fn format_chat_prompt(system_prompt: &str, history: &[MessageRecord], user_message: &str) -> String {
    let mut out = String::new();
    if !system_prompt.trim().is_empty() {
        out.push_str("<|im_start|>system\n");
        out.push_str(system_prompt.trim());
        out.push_str("\n<|im_end|>\n");
    }

    // Keep only the most recent 4 messages and cap old bodies to reduce prompt prefill wait on mobile.
    let start = history.len().saturating_sub(4);
    for msg in &history[start..] {
        let role = match msg.role.as_str() {
            "user" => "user",
            "assistant" => "assistant",
            _ => "user",
        };
        let trimmed = msg.content.trim();
        let max_chars = if role == "assistant" { 320 } else { 240 };
        let body: String = if trimmed.chars().count() > max_chars {
            let cut: String = trimmed.chars().take(max_chars).collect();
            format!("{cut}...")
        } else {
            trimmed.to_string()
        };
        out.push_str(&format!("<|im_start|>{role}\n{body}\n<|im_end|>\n"));
    }

    out.push_str("<|im_start|>user\n");
    out.push_str(user_message.trim());
    out.push_str("\n<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n");
    out
}
