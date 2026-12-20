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

    // Keep only the most recent 12 turns to protect small context windows on mobile.
    let start = history.len().saturating_sub(4);
    for msg in &history[start..] {
        let role = match msg.role.as_str() {
            "user" => "user",
            "assistant" => "assistant",
            _ => "user",
        };
        out.push_str(&format!("<|im_start|>{role}\n{}\n<|im_end|>\n", msg.content.trim()));
    }

    out.push_str("<|im_start|>user\n");
    out.push_str(user_message.trim());
    out.push_str("\n<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n");
    out
}
