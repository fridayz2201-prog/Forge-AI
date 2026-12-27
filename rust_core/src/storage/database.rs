//! Local SQLite persistence layer using bundled rusqlite.
//! Stores model registry, download history, chat conversations/messages, benchmarks,
//! activity log, and validated app settings. Zero cloud sync or telemetry.

use crate::config::AppSettings;
use crate::error::ForgeResult;
use crate::model::metadata::{ModelFormat, ModelRecord};
use chrono::Utc;
use parking_lot::Mutex;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::path::Path;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DownloadRecord {
    pub id: String,
    pub url: String,
    pub file_name: String,
    pub dest_path: String,
    pub bytes_downloaded: u64,
    pub total_bytes: Option<u64>,
    pub expected_sha256: Option<String>,
    pub status: String,
    pub error_message: Option<String>,
    pub updated_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConversationRecord {
    pub id: String,
    pub title: String,
    pub model_id: Option<String>,
    pub system_prompt: String,
    pub created_at: String,
    pub updated_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MessageRecord {
    pub id: String,
    pub conversation_id: String,
    pub role: String,
    pub content: String,
    pub tokens_generated: Option<u32>,
    pub duration_ms: Option<u64>,
    pub created_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BenchmarkRecord {
    pub id: String,
    pub model_id: String,
    pub model_name: String,
    pub load_time_ms: u64,
    pub ttft_ms: u64,
    pub tokens_generated: u32,
    pub tokens_per_second: f64,
    pub total_duration_ms: u64,
    pub approx_rss_mb: u64,
    pub threads: u32,
    pub context_length: u32,
    pub created_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ActivityRecord {
    pub id: i64,
    pub category: String,
    pub message: String,
    pub created_at: String,
}

pub struct ForgeDatabase {
    conn: Mutex<Connection>,
}

impl ForgeDatabase {
    pub fn open(db_path: &Path) -> ForgeResult<Self> {
        if let Some(parent) = db_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let conn = Connection::open(db_path)?;
        conn.execute_batch(
            "PRAGMA journal_mode = WAL;
             PRAGMA foreign_keys = ON;
             PRAGMA busy_timeout = 5000;",
        )?;
        let db = Self {
            conn: Mutex::new(conn),
        };
        db.init_schema()?;
        Ok(db)
    }

    pub fn open_in_memory() -> ForgeResult<Self> {
        let conn = Connection::open_in_memory()?;
        conn.execute_batch("PRAGMA foreign_keys = ON;")?;
        let db = Self {
            conn: Mutex::new(conn),
        };
        db.init_schema()?;
        Ok(db)
    }

    fn init_schema(&self) -> ForgeResult<()> {
        let conn = self.conn.lock();
        conn.execute_batch(
            "CREATE TABLE IF NOT EXISTS models (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                file_path TEXT NOT NULL UNIQUE,
                format TEXT NOT NULL,
                file_size_bytes INTEGER NOT NULL,
                sha256 TEXT NOT NULL,
                quantization TEXT NOT NULL,
                architecture TEXT,
                parameter_hint_b REAL,
                gguf_version INTEGER,
                import_source TEXT NOT NULL,
                compatibility_status TEXT NOT NULL,
                estimated_ram_mb INTEGER NOT NULL,
                runtime_status TEXT NOT NULL DEFAULT 'Unloaded',
                last_used_at TEXT,
                created_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_models_sha256 ON models(sha256);

            CREATE TABLE IF NOT EXISTS downloads (
                id TEXT PRIMARY KEY,
                url TEXT NOT NULL,
                file_name TEXT NOT NULL,
                dest_path TEXT NOT NULL,
                bytes_downloaded INTEGER NOT NULL DEFAULT 0,
                total_bytes INTEGER,
                expected_sha256 TEXT,
                status TEXT NOT NULL,
                error_message TEXT,
                updated_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS conversations (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                model_id TEXT,
                system_prompt TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS messages (
                id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                tokens_generated INTEGER,
                duration_ms INTEGER,
                created_at TEXT NOT NULL,
                FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON DELETE CASCADE
            );
            CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id);

            CREATE TABLE IF NOT EXISTS benchmarks (
                id TEXT PRIMARY KEY,
                model_id TEXT NOT NULL,
                model_name TEXT NOT NULL,
                load_time_ms INTEGER NOT NULL,
                ttft_ms INTEGER NOT NULL,
                tokens_generated INTEGER NOT NULL,
                tokens_per_second REAL NOT NULL,
                total_duration_ms INTEGER NOT NULL,
                approx_rss_mb INTEGER NOT NULL,
                threads INTEGER NOT NULL,
                context_length INTEGER NOT NULL,
                created_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS activity_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                category TEXT NOT NULL,
                message TEXT NOT NULL,
                created_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );",
        )?;
        Ok(())
    }

    // ---- Models ----

    pub fn upsert_model(&self, m: &ModelRecord) -> ForgeResult<()> {
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO models (
                id, name, file_path, format, file_size_bytes, sha256,
                quantization, architecture, parameter_hint_b, gguf_version,
                import_source, compatibility_status, estimated_ram_mb,
                runtime_status, last_used_at, created_at
            ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16)
            ON CONFLICT(id) DO UPDATE SET
                name = excluded.name,
                compatibility_status = excluded.compatibility_status,
                estimated_ram_mb = excluded.estimated_ram_mb,
                runtime_status = excluded.runtime_status,
                last_used_at = excluded.last_used_at",
            params![
                m.id,
                m.name,
                m.file_path,
                m.format.as_str(),
                m.file_size_bytes as i64,
                m.sha256,
                m.quantization,
                m.architecture,
                m.parameter_hint_b,
                m.gguf_version.map(|v| v as i64),
                m.import_source,
                m.compatibility_status,
                m.estimated_ram_mb as i64,
                m.runtime_status,
                m.last_used_at,
                m.created_at,
            ],
        )?;
        Ok(())
    }

    pub fn list_models(&self) -> ForgeResult<Vec<ModelRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "SELECT id, name, file_path, format, file_size_bytes, sha256,
                    quantization, architecture, parameter_hint_b, gguf_version,
                    import_source, compatibility_status, estimated_ram_mb,
                    runtime_status, last_used_at, created_at
             FROM models ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map([], map_model_row)?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn get_model(&self, id: &str) -> ForgeResult<Option<ModelRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "SELECT id, name, file_path, format, file_size_bytes, sha256,
                    quantization, architecture, parameter_hint_b, gguf_version,
                    import_source, compatibility_status, estimated_ram_mb,
                    runtime_status, last_used_at, created_at
             FROM models WHERE id = ?1",
        )?;
        Ok(stmt.query_row([id], map_model_row).optional()?)
    }

    pub fn find_model_by_sha256(&self, sha256: &str) -> ForgeResult<Option<ModelRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "SELECT id, name, file_path, format, file_size_bytes, sha256,
                    quantization, architecture, parameter_hint_b, gguf_version,
                    import_source, compatibility_status, estimated_ram_mb,
                    runtime_status, last_used_at, created_at
             FROM models WHERE sha256 = ?1 LIMIT 1",
        )?;
        Ok(stmt.query_row([sha256], map_model_row).optional()?)
    }

    pub fn rename_model(&self, id: &str, new_name: &str) -> ForgeResult<bool> {
        let conn = self.conn.lock();
        let changed = conn.execute(
            "UPDATE models SET name = ?1 WHERE id = ?2",
            params![new_name.trim(), id],
        )?;
        Ok(changed > 0)
    }

    pub fn update_model_runtime_status(&self, id: &str, status: &str, touch_used: bool) -> ForgeResult<()> {
        let conn = self.conn.lock();
        if touch_used {
            let now = Utc::now().to_rfc3339();
            conn.execute(
                "UPDATE models SET runtime_status = ?1, last_used_at = ?2 WHERE id = ?3",
                params![status, now, id],
            )?;
        } else {
            conn.execute(
                "UPDATE models SET runtime_status = ?1 WHERE id = ?2",
                params![status, id],
            )?;
        }
        Ok(())
    }

    pub fn reset_all_runtime_statuses(&self) -> ForgeResult<()> {
        let conn = self.conn.lock();
        conn.execute("UPDATE models SET runtime_status = 'Unloaded'", [])?;
        Ok(())
    }

    pub fn delete_model_record(&self, id: &str) -> ForgeResult<bool> {
        let conn = self.conn.lock();
        let changed = conn.execute("DELETE FROM models WHERE id = ?1", [id])?;
        Ok(changed > 0)
    }

    // ---- Downloads ----

    pub fn upsert_download(&self, d: &DownloadRecord) -> ForgeResult<()> {
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO downloads (
                id, url, file_name, dest_path, bytes_downloaded,
                total_bytes, expected_sha256, status, error_message, updated_at
            ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10)
            ON CONFLICT(id) DO UPDATE SET
                bytes_downloaded = excluded.bytes_downloaded,
                total_bytes = excluded.total_bytes,
                status = excluded.status,
                error_message = excluded.error_message,
                updated_at = excluded.updated_at",
            params![
                d.id,
                d.url,
                d.file_name,
                d.dest_path,
                d.bytes_downloaded as i64,
                d.total_bytes.map(|v| v as i64),
                d.expected_sha256,
                d.status,
                d.error_message,
                d.updated_at,
            ],
        )?;
        Ok(())
    }

    pub fn list_downloads(&self) -> ForgeResult<Vec<DownloadRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "SELECT id, url, file_name, dest_path, bytes_downloaded,
                    total_bytes, expected_sha256, status, error_message, updated_at
             FROM downloads ORDER BY updated_at DESC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(DownloadRecord {
                id: row.get(0)?,
                url: row.get(1)?,
                file_name: row.get(2)?,
                dest_path: row.get(3)?,
                bytes_downloaded: row.get::<_, i64>(4)? as u64,
                total_bytes: row.get::<_, Option<i64>>(5)?.map(|v| v as u64),
                expected_sha256: row.get(6)?,
                status: row.get(7)?,
                error_message: row.get(8)?,
                updated_at: row.get(9)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    // ---- Conversations & Messages ----

    pub fn create_conversation(&self, c: &ConversationRecord) -> ForgeResult<()> {
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO conversations (id, title, model_id, system_prompt, created_at, updated_at)
             VALUES (?1,?2,?3,?4,?5,?6)",
            params![c.id, c.title, c.model_id, c.system_prompt, c.created_at, c.updated_at],
        )?;
        Ok(())
    }

    pub fn get_conversation_system_prompt(&self, id: &str) -> ForgeResult<Option<String>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare("SELECT system_prompt FROM conversations WHERE id = ?1 LIMIT 1")?;
        let mut rows = stmt.query([id])?;
        if let Some(row) = rows.next()? {
            Ok(Some(row.get(0)?))
        } else {
            Ok(None)
        }
    }

    pub fn list_conversations(&self) -> ForgeResult<Vec<ConversationRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "SELECT id, title, model_id, system_prompt, created_at, updated_at
             FROM conversations ORDER BY updated_at DESC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(ConversationRecord {
                id: row.get(0)?,
                title: row.get(1)?,
                model_id: row.get(2)?,
                system_prompt: row.get(3)?,
                created_at: row.get(4)?,
                updated_at: row.get(5)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn add_message(&self, m: &MessageRecord) -> ForgeResult<()> {
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO messages (id, conversation_id, role, content, tokens_generated, duration_ms, created_at)
             VALUES (?1,?2,?3,?4,?5,?6,?7)",
            params![
                m.id,
                m.conversation_id,
                m.role,
                m.content,
                m.tokens_generated.map(|v| v as i64),
                m.duration_ms.map(|v| v as i64),
                m.created_at,
            ],
        )?;
        conn.execute(
            "UPDATE conversations SET updated_at = ?1 WHERE id = ?2",
            params![m.created_at, m.conversation_id],
        )?;
        Ok(())
    }

    pub fn list_messages(&self, conversation_id: &str) -> ForgeResult<Vec<MessageRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "SELECT id, conversation_id, role, content, tokens_generated, duration_ms, created_at
             FROM messages WHERE conversation_id = ?1 ORDER BY created_at ASC",
        )?;
        let rows = stmt.query_map([conversation_id], |row| {
            Ok(MessageRecord {
                id: row.get(0)?,
                conversation_id: row.get(1)?,
                role: row.get(2)?,
                content: row.get(3)?,
                tokens_generated: row.get::<_, Option<i64>>(4)?.map(|v| v as u32),
                duration_ms: row.get::<_, Option<i64>>(5)?.map(|v| v as u64),
                created_at: row.get(6)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    pub fn clear_all_conversations(&self) -> ForgeResult<()> {
        let conn = self.conn.lock();
        conn.execute("DELETE FROM messages", [])?;
        conn.execute("DELETE FROM conversations", [])?;
        Ok(())
    }

    // ---- Benchmarks ----

    pub fn insert_benchmark(&self, b: &BenchmarkRecord) -> ForgeResult<()> {
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO benchmarks (
                id, model_id, model_name, load_time_ms, ttft_ms, tokens_generated,
                tokens_per_second, total_duration_ms, approx_rss_mb, threads,
                context_length, created_at
            ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12)",
            params![
                b.id,
                b.model_id,
                b.model_name,
                b.load_time_ms as i64,
                b.ttft_ms as i64,
                b.tokens_generated as i64,
                b.tokens_per_second,
                b.total_duration_ms as i64,
                b.approx_rss_mb as i64,
                b.threads as i64,
                b.context_length as i64,
                b.created_at,
            ],
        )?;
        Ok(())
    }

    pub fn list_benchmarks(&self) -> ForgeResult<Vec<BenchmarkRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "SELECT id, model_id, model_name, load_time_ms, ttft_ms, tokens_generated,
                    tokens_per_second, total_duration_ms, approx_rss_mb, threads,
                    context_length, created_at
             FROM benchmarks ORDER BY created_at DESC LIMIT 50",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(BenchmarkRecord {
                id: row.get(0)?,
                model_id: row.get(1)?,
                model_name: row.get(2)?,
                load_time_ms: row.get::<_, i64>(3)? as u64,
                ttft_ms: row.get::<_, i64>(4)? as u64,
                tokens_generated: row.get::<_, i64>(5)? as u32,
                tokens_per_second: row.get(6)?,
                total_duration_ms: row.get::<_, i64>(7)? as u64,
                approx_rss_mb: row.get::<_, i64>(8)? as u64,
                threads: row.get::<_, i64>(9)? as u32,
                context_length: row.get::<_, i64>(10)? as u32,
                created_at: row.get(11)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    // ---- Activity Log ----

    pub fn log_activity(&self, category: &str, message: &str) -> ForgeResult<()> {
        let conn = self.conn.lock();
        let now = Utc::now().to_rfc3339();
        conn.execute(
            "INSERT INTO activity_log (category, message, created_at) VALUES (?1,?2,?3)",
            params![category, message, now],
        )?;
        // Keep activity table bounded for low storage footprint.
        conn.execute(
            "DELETE FROM activity_log WHERE id NOT IN (SELECT id FROM activity_log ORDER BY id DESC LIMIT 100)",
            [],
        )?;
        Ok(())
    }

    pub fn list_activity(&self, limit: usize) -> ForgeResult<Vec<ActivityRecord>> {
        let conn = self.conn.lock();
        let mut stmt = conn.prepare(
            "SELECT id, category, message, created_at FROM activity_log ORDER BY id DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map([limit as i64], |row| {
            Ok(ActivityRecord {
                id: row.get(0)?,
                category: row.get(1)?,
                message: row.get(2)?,
                created_at: row.get(3)?,
            })
        })?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    }

    // ---- Settings ----

    pub fn save_settings(&self, settings: &AppSettings) -> ForgeResult<()> {
        settings.validate()?;
        let json = serde_json::to_string(settings)?;
        let conn = self.conn.lock();
        conn.execute(
            "INSERT INTO settings (key, value) VALUES ('app_settings', ?1)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            [json],
        )?;
        Ok(())
    }

    pub fn load_settings(&self) -> ForgeResult<AppSettings> {
        let conn = self.conn.lock();
        let raw: Option<String> = conn
            .query_row(
                "SELECT value FROM settings WHERE key = 'app_settings'",
                [],
                |row| row.get(0),
            )
            .optional()?;
        match raw {
            Some(json) => Ok(serde_json::from_str(&json).unwrap_or_default()),
            None => Ok(AppSettings::default()),
        }
    }
}

fn map_model_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<ModelRecord> {
    let format_str: String = row.get(3)?;
    Ok(ModelRecord {
        id: row.get(0)?,
        name: row.get(1)?,
        file_path: row.get(2)?,
        format: ModelFormat::from_db(&format_str),
        file_size_bytes: row.get::<_, i64>(4)? as u64,
        sha256: row.get(5)?,
        quantization: row.get(6)?,
        architecture: row.get(7)?,
        parameter_hint_b: row.get(8)?,
        gguf_version: row.get::<_, Option<i64>>(9)?.map(|v| v as u32),
        import_source: row.get(10)?,
        compatibility_status: row.get(11)?,
        estimated_ram_mb: row.get::<_, i64>(12)? as u64,
        runtime_status: row.get(13)?,
        last_used_at: row.get(14)?,
        created_at: row.get(15)?,
    })
}
