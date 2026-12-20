//! Unified error types for FORGE AI with safe, user-facing messages.

use thiserror::Error;

#[derive(Error, Debug)]
pub enum ForgeError {
    #[error("Invalid input: {0}")]
    InvalidInput(String),

    #[error("Security policy violation: {0}")]
    Security(String),

    #[error("Unsupported model format: {0}")]
    UnsupportedFormat(String),

    #[error("Model not found: {0}")]
    NotFound(String),

    #[error("Insufficient memory: {0}")]
    InsufficientMemory(String),

    #[error("Insufficient storage: {0}")]
    InsufficientStorage(String),

    #[error("Inference backend unavailable: {0}")]
    BackendUnavailable(String),

    #[error("Operation cancelled")]
    Cancelled,

    #[error("Download failed: {0}")]
    Download(String),

    #[error("Authentication required: {0}")]
    AuthRequired(String),

    #[error("Database error: {0}")]
    Database(String),

    #[error("I/O error: {0}")]
    Io(String),

    #[error("Integrity check failed: {0}")]
    Integrity(String),

    #[error("Runtime error: {0}")]
    Runtime(String),
}

pub type ForgeResult<T> = Result<T, ForgeError>;

impl From<std::io::Error> for ForgeError {
    fn from(err: std::io::Error) -> Self {
        ForgeError::Io(err.to_string())
    }
}

impl From<rusqlite::Error> for ForgeError {
    fn from(err: rusqlite::Error) -> Self {
        ForgeError::Database(err.to_string())
    }
}

impl From<serde_json::Error> for ForgeError {
    fn from(err: serde_json::Error) -> Self {
        ForgeError::InvalidInput(format!("JSON error: {err}"))
    }
}
