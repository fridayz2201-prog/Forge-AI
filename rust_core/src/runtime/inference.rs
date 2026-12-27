//! Prompt formatting and inference orchestration (offline chat history -> GGUF prompt).

use crate::storage::database::MessageRecord;

/// Formats conversation history into a clean ChatML-compatible prompt suitable for
/// small instruction-tuned GGUF models (Qwen, SmolLM, Llama, Phi, etc.).
pub fn format_chat_prompt(system_prompt: &str, history: &[MessageRecord], user_message: &str) -> String {
    let sys = system_prompt.trim();
    let usr = user_message.trim();
    let start = history.len().saturating_sub(4);
    let est = sys.len() + usr.len() + (history.len() - start) * 280 + 160;
    let mut out = String::with_capacity(est);

    if !sys.is_empty() {
        out.push_str("<|im_start|>system\n");
        out.push_str(sys);
        out.push_str("\n<|im_end|>\n");
    }

    // Keep only the most recent 4 messages and cap old bodies to reduce prompt prefill wait on mobile.
    for msg in &history[start..] {
        let (role, max_chars) = if msg.role == "assistant" {
            ("assistant", 320)
        } else {
            ("user", 240)
        };
        let trimmed = msg.content.trim();
        out.push_str("<|im_start|>");
        out.push_str(role);
        out.push('\n');
        match trimmed.char_indices().nth(max_chars) {
            Some((byte_idx, _)) => {
                out.push_str(&trimmed[..byte_idx]);
                out.push_str("...");
            }
            None => out.push_str(trimmed),
        }
        out.push_str("\n<|im_end|>\n");
    }

    out.push_str("<|im_start|>user\n");
    out.push_str(usr);
    out.push_str("\n<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n");
    out
}
