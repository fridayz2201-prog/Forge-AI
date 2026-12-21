package com.forgeai.app.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MemoryVaultStats(
    val totalEntries: Int = 0,
    val totalBytes: Long = 0L,
    val maxBytes: Long = ForgeMemoryVault.MAX_VAULT_BYTES,
    val vaultPath: String = "",
    val fileCount: Int = 0
)

/**
 * Ultra-lightweight automatic Markdown memory vault for Forge AI.
 *
 * - Source of truth: plain .md files (profile.md, preferences.md, topics.md, notes.md)
 *   readable in any file explorer (no Obsidian required).
 * - Search index: SQLite FTS4 (with automatic LIKE fallback) for ~1-5 ms recall even at 5 MB.
 * - Auto-capture: lightweight compiled regex rules (< 0.5 ms, zero extra LLM call).
 */
class ForgeMemoryVault(private val context: Context) {

    companion object {
        const val MAX_VAULT_BYTES = 5L * 1024L * 1024L // 5 MB (~800k+ words)
        const val MEM_TAG_START = "[MEM_CTX:"
        const val MEM_TAG_END = "]"

        private const val DB_NAME = "forge_memory_vault.db"
        private const val DB_VERSION = 1

        private val CATEGORY_FILES = listOf(
            "profile" to "profile.md",
            "preferences" to "preferences.md",
            "topics" to "topics.md",
            "notes" to "notes.md"
        )

        private val STOP_WORDS = setOf(
            "the", "and", "for", "that", "this", "with", "you", "your", "are", "was",
            "were", "have", "has", "had", "not", "but", "what", "when", "where", "which",
            "who", "whom", "why", "how", "can", "could", "would", "should", "will", "just",
            "about", "into", "from", "they", "them", "their", "then", "than", "also", "very",
            "some", "more", "most", "much", "many", "like", "know", "want", "need", "tell",
            "give", "make", "take", "does", "did", "been", "being", "here", "there", "please",
            "hey", "hello", "hi", "yes", "yeah", "okay", "ok", "thanks", "thank"
        )

        // Compiled once for < 0.5 ms auto-capture
        private val PROFILE_REGEX = Regex(
            "(?i)\\b(?:my name is|call me|i(?:'m| am) called|i live in|i(?:'m| am) from|i work as|my job is|i(?:'m| am) a(?:n)?\\s+[a-z][a-z\\s]{2,30})\\b[^.!?\n]{0,80}"
        )
        private val PREF_REGEX = Regex(
            "(?i)\\b(?:i (?:really\\s+)?(?:like|love|prefer|enjoy|hate|dislike|always want|never want)|my favorite\\s+[a-z\\s]{2,25}\\s+is|keep (?:your )?(?:answers|replies)\\s+[a-z\\s]{2,30})\\b[^.!?\n]{0,90}"
        )
        private val TOPIC_REGEX = Regex(
            "(?i)\\b(?:i(?:'m| am) (?:working on|building|learning|studying|playing|making|planning|obsessed with|into)|my project is|let(?:'s| us) talk about)\\b[^.!?\n]{0,90}"
        )
        private val NOTE_REGEX = Regex(
            "(?i)(?:^|\\b)(?:remember(?: that| this)?|don't forget(?: that)?|dont forget(?: that)?|note that|save this(?: fact)?|keep in mind(?: that)?)\\s*[:,]?\\s+([^.!?\n]{3,140})"
        )
        private val WORD_REGEX = Regex("[a-zA-Z0-9_]{3,}")
        private val DATE_TAG_REGEX = Regex("\\s*\\*\\(\\d{4}-\\d{2}-\\d{2}\\)\\*\\s*$")
        private val STRIP_MEM_PREFIX_REGEX = Regex("^\\[MEM_CTX:[^\\]]*\\]\\s*")

        /** Strips hidden memory context prefix from a user message before rendering in UI. */
        fun stripInjectedTag(content: String): String {
            return if (content.startsWith(MEM_TAG_START)) {
                content.replaceFirst(STRIP_MEM_PREFIX_REGEX, "")
            } else {
                content
            }
        }
    }

    private val vaultDir: File = resolveVaultDir()
    private val dbHelper = MemoryDbHelper(context.applicationContext)
    private var ftsAvailable: Boolean = true
    private var lastSyncedSignature: String = ""

    init {
        runCatching {
            ensureMarkdownFiles()
            ftsAvailable = dbHelper.checkFtsAvailable()
            syncFromDiskIfNeeded(force = false)
        }
    }

    private fun resolveVaultDir(): File {
        runCatching {
            val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            if (docs != null) {
                val candidate = File(docs, "ForgeAI/memories")
                if ((candidate.mkdirs() || candidate.exists()) && candidate.canWrite()) {
                    val probe = File(candidate, ".write_test")
                    probe.writeText("ok")
                    probe.delete()
                    return candidate
                }
            }
        }
        val fallback = File(context.getExternalFilesDir(null) ?: context.filesDir, "memories")
        runCatching { fallback.mkdirs() }
        return fallback
    }

    private fun ensureMarkdownFiles() {
        for ((cat, filename) in CATEGORY_FILES) {
            val f = File(vaultDir, filename)
            if (!f.exists()) {
                val title = cat.replaceFirstChar { it.uppercaseChar() }
                runCatching {
                    f.writeText("# Forge AI $title\n\n")
                }
            }
        }
    }

    private fun currentDate(): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun normalize(text: String): String {
        return text.trim()
            .replaceFirst(Regex("^[-*]\\s+"), "")
            .replace(DATE_TAG_REGEX, "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun computeDiskSignature(): String {
        val sb = StringBuilder()
        for ((_, name) in CATEGORY_FILES) {
            val f = File(vaultDir, name)
            sb.append(name).append(':').append(f.length()).append(':').append(f.lastModified()).append('|')
        }
        return sb.toString()
    }

    @Synchronized
    fun getStats(): MemoryVaultStats {
        var bytes = 0L
        var files = 0
        for ((_, name) in CATEGORY_FILES) {
            val f = File(vaultDir, name)
            if (f.exists()) {
                bytes += f.length()
                files += 1
            }
        }
        val count = runCatching {
            val db = dbHelper.readableDatabase
            db.rawQuery("SELECT COUNT(*) FROM memories", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }.getOrDefault(0)
        return MemoryVaultStats(
            totalEntries = count,
            totalBytes = bytes,
            maxBytes = MAX_VAULT_BYTES,
            vaultPath = vaultDir.absolutePath,
            fileCount = files
        )
    }

    @Synchronized
    fun listRecent(limit: Int = 50): List<String> {
        syncFromDiskIfNeeded(force = false)
        return runCatching {
            val db = dbHelper.readableDatabase
            val out = mutableListOf<String>()
            db.rawQuery(
                "SELECT text FROM memories ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(c.getString(0))
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * Automatically detects and saves personal facts, preferences, topics, and explicit notes
     * from a normal user chat message. Runs in < 0.5 ms with zero LLM overhead.
     */
    @Synchronized
    fun autoCapture(rawUserText: String): List<String> {
        val text = rawUserText.trim()
        if (text.length < 4 || text.length > 600) return emptyList()

        // Explicit /remember shortcut still works if typed
        if (text.startsWith("/remember ", ignoreCase = true)) {
            val fact = text.substring(10).trim()
            return if (saveFact("notes", fact)) listOf(fact) else emptyList()
        }

        // Skip questions unless they explicitly say "remember"
        val isQuestion = text.endsWith("?")
        val saved = mutableListOf<String>()

        NOTE_REGEX.find(text)?.let { m ->
            val fact = m.groupValues.getOrNull(1)?.trim().orEmpty()
            if (fact.length >= 3 && saveFact("notes", fact)) {
                saved.add(fact)
            }
        }

        if (!isQuestion) {
            PROFILE_REGEX.find(text)?.let { m ->
                val fact = m.value.trim()
                if (fact.length in 6..120 && saveFact("profile", fact)) {
                    saved.add(fact)
                }
            }
            PREF_REGEX.find(text)?.let { m ->
                val fact = m.value.trim()
                if (fact.length in 6..120 && saveFact("preferences", fact)) {
                    saved.add(fact)
                }
            }
            TOPIC_REGEX.find(text)?.let { m ->
                val fact = m.value.trim()
                if (fact.length in 6..120 && saveFact("topics", fact)) {
                    saved.add(fact)
                }
            }
        }

        return saved
    }

    @Synchronized
    fun saveFact(category: String, rawFact: String): Boolean {
        val clean = normalize(rawFact)
        if (clean.length < 3 || clean.length > 260) return false

        val stats = getStats()
        if (stats.totalBytes + clean.length + 32 > MAX_VAULT_BYTES) {
            return false
        }

        val normKey = clean.lowercase(Locale.ROOT)
        val db = dbHelper.writableDatabase

        // Fast duplicate check
        val exists = runCatching {
            db.rawQuery(
                "SELECT 1 FROM memories WHERE norm_key = ? LIMIT 1",
                arrayOf(normKey)
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
        if (exists) return false

        val targetName = CATEGORY_FILES.firstOrNull { it.first == category }?.second ?: "notes.md"
        val file = File(vaultDir, targetName)
        val dateStr = currentDate()
        runCatching {
            ensureMarkdownFiles()
            file.appendText("- $clean *($dateStr)*\n")
        }.onFailure {
            return false
        }

        insertIntoDb(db, category, clean, normKey, dateStr)
        lastSyncedSignature = computeDiskSignature()
        return true
    }

    @Synchronized
    fun removeFact(factText: String): Boolean {
        val clean = normalize(factText)
        val normKey = clean.lowercase(Locale.ROOT)
        var removedAny = false

        for ((_, name) in CATEGORY_FILES) {
            val f = File(vaultDir, name)
            if (!f.exists()) continue
            val lines = f.readLines()
            val kept = lines.filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("- ") && normalize(trimmed).lowercase(Locale.ROOT) == normKey
            }
            if (kept.size != lines.size) {
                runCatching { f.writeText(kept.joinToString("\n") + "\n") }
                removedAny = true
            }
        }

        syncFromDiskIfNeeded(force = true)
        return removedAny
    }

    /**
     * Re-indexes all Markdown files in the vault ONLY if a file changed on disk.
     * Supports editing or dropping a 5 MB novel directly via file explorer.
     */
    @Synchronized
    fun syncFromDiskIfNeeded(force: Boolean = false) {
        ensureMarkdownFiles()
        val sig = computeDiskSignature()
        if (!force && sig == lastSyncedSignature && lastSyncedSignature.isNotEmpty()) {
            return
        }

        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM memories")
            if (ftsAvailable) {
                runCatching { db.execSQL("DELETE FROM memories_fts") }
            }
            val seen = HashSet<String>(512)
            for ((cat, name) in CATEGORY_FILES) {
                val f = File(vaultDir, name)
                if (!f.exists()) continue
                runCatching { f.forEachLine { line ->
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachLine
                    val clean = normalize(trimmed)
                    if (clean.length < 3) return@forEachLine
                    val normKey = clean.lowercase(Locale.ROOT)
                    if (seen.add(normKey)) {
                        insertIntoDb(db, cat, clean, normKey, currentDate())
                    }
                } }
            }
            db.setTransactionSuccessful()
            lastSyncedSignature = computeDiskSignature()
        } finally {
            db.endTransaction()
        }
    }

    private fun insertIntoDb(
        db: SQLiteDatabase,
        category: String,
        text: String,
        normKey: String,
        dateStr: String
    ) {
        val cv = ContentValues().apply {
            put("category", category)
            put("text", text)
            put("norm_key", normKey)
            put("created_at", dateStr)
        }
        val rowId = db.insert("memories", null, cv)
        if (ftsAvailable && rowId > 0) {
            runCatching {
                val ftsCv = ContentValues().apply {
                    put("docid", rowId)
                    put("category", category)
                    put("text", text)
                }
                db.insert("memories_fts", null, ftsCv)
            }
        }
    }

    /**
     * Ultra-fast (~1-5 ms even at 5 MB) retrieval of top relevant memory snippets.
     * Capped at maxChars (~90-110 tokens) so chat speed stays fast on Poco X3 NFC.
     */
    @Synchronized
    fun recallRelevant(query: String, maxSnippets: Int = 3, maxChars: Int = 380): List<String> {
        syncFromDiskIfNeeded(force = false)
        val keywords = WORD_REGEX.findAll(query.lowercase(Locale.ROOT))
            .map { it.value }
            .filter { it !in STOP_WORDS && it.length >= 3 }
            .distinct()
            .take(6)
            .toList()

        val candidates = if (keywords.isNotEmpty()) {
            queryByKeywords(keywords, maxSnippets)
        } else {
            emptyList()
        }

        val out = mutableListOf<String>()
        var used = 0
        for (item in candidates) {
            val clipped = if (item.length > 150) item.take(147) + "..." else item
            if (used + clipped.length > maxChars && out.isNotEmpty()) break
            out.add(clipped)
            used += clipped.length + 2
        }
        return out
    }

    /** Small static snapshot for a new chat's system prompt (profile + preferences only). */
    @Synchronized
    fun buildCoreSystemSummary(maxChars: Int = 320): String {
        syncFromDiskIfNeeded(force = false)
        val rows = runCatching {
            val db = dbHelper.readableDatabase
            val out = mutableListOf<String>()
            db.rawQuery(
                "SELECT text FROM memories WHERE category IN ('profile','preferences') ORDER BY id DESC LIMIT 6",
                null
            ).use { c ->
                while (c.moveToNext()) out.add(c.getString(0))
            }
            out
        }.getOrDefault(emptyList())

        if (rows.isEmpty()) return ""
        val sb = StringBuilder()
        for (r in rows) {
            val line = "- $r\n"
            if (sb.length + line.length > maxChars && sb.isNotEmpty()) break
            sb.append(line)
        }
        return sb.toString().trim()
    }

    private fun queryByKeywords(keywords: List<String>, limit: Int): List<String> {
        val db = dbHelper.readableDatabase
        if (ftsAvailable) {
            val matchExpr = keywords.joinToString(" OR ") { "$it*" }
            val ftsRes = runCatching {
                val out = mutableListOf<String>()
                db.rawQuery(
                    "SELECT text FROM memories_fts WHERE memories_fts MATCH ? LIMIT ?",
                    arrayOf(matchExpr, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) out.add(c.getString(0))
                }
                out
            }.getOrNull()
            if (ftsRes != null && ftsRes.isNotEmpty()) return ftsRes
        }

        // Safe fallback using indexed LIKE search
        return runCatching {
            val where = keywords.joinToString(" OR ") { "norm_key LIKE ?" }
            val args = keywords.map { "%$it%" }.toTypedArray() + limit.toString()
            val out = mutableListOf<String>()
            db.rawQuery(
                "SELECT text FROM memories WHERE $where ORDER BY id DESC LIMIT ?",
                args
            ).use { c ->
                while (c.moveToNext()) out.add(c.getString(0))
            }
            out
        }.getOrDefault(emptyList())
    }

    private class MemoryDbHelper(context: Context) :
        SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS memories (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    category TEXT NOT NULL,
                    text TEXT NOT NULL,
                    norm_key TEXT NOT NULL UNIQUE,
                    created_at TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_cat ON memories(category)")
            runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts4(category, text, tokenize=simple)"
                )
            }
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS memories")
            runCatching { db.execSQL("DROP TABLE IF EXISTS memories_fts") }
            onCreate(db)
        }

        fun checkFtsAvailable(): Boolean {
            return runCatching {
                readableDatabase.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name='memories_fts'",
                    null
                ).use { it.moveToFirst() }
            }.getOrDefault(false)
        }
    }
}
