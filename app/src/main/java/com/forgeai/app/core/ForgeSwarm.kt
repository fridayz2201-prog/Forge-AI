package com.forgeai.app.core

import android.content.Context
import org.json.JSONObject

enum class SwarmRole(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String,
    val systemRule: String,
    val bgColorHex: Long,
    val accentColorHex: Long
) {
    ARCHITECT(
        id = "architect",
        label = "Architect",
        shortLabel = "Arch",
        description = "Plans 3-5 tight steps & key constraints before building.",
        systemRule = "You are ARCHITECT. Output ONLY a tight 3-5 bullet plan and constraints (max 80 words). No fluff.",
        bgColorHex = 0x1E00BCD4,      // light translucent cyan
        accentColorHex = 0xFF4DD0E1   // soft cyan
    ),
    BUILDER(
        id = "builder",
        label = "Builder",
        shortLabel = "Build",
        description = "Creates the actual code, draft, or answer from the plan.",
        systemRule = "You are BUILDER. Produce the complete answer, code, or draft following the plan. Be concrete and direct.",
        bgColorHex = 0x1EFF9800,      // light translucent amber
        accentColorHex = 0xFFFFB74D   // soft amber
    ),
    CRITIC(
        id = "critic",
        label = "Critic",
        shortLabel = "Crit",
        description = "Checks for real bugs or gaps. Replies PASS if solid.",
        systemRule = "You are CRITIC. Find ONLY real bugs, missed requirements, or weak logic (max 4 short bullets). If solid, reply ONLY: PASS",
        bgColorHex = 0x1EF44336,      // light translucent coral/red
        accentColorHex = 0xFFE57373   // soft coral
    ),
    FINALIZER(
        id = "finalizer",
        label = "Finalizer",
        shortLabel = "Final",
        description = "Applies valid fixes and delivers one clean final reply.",
        systemRule = "You are FINALIZER. Apply the critic's valid fixes to the draft and output ONE clean final answer with no meta-talk.",
        bgColorHex = 0x1E4CAF50,      // light translucent emerald
        accentColorHex = 0xFF81C784   // soft emerald
    );

    companion object {
        fun fromId(id: String?): SwarmRole? =
            if (id == null) null else entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

/**
 * Lightweight sequential Swarm Team manager for FORGE AI.
 * Stores toggle state + role-to-model assignments in SharedPreferences.
 * Uses zero-schema-change message tags ([SWARM:role]) so role badges and
 * light-opacity background tints render cleanly above every Swarm message.
 */
object ForgeSwarm {

    private const val PREFS = "forge_swarm_prefs"
    private const val KEY_ENABLED = "swarm_enabled"
    private const val KEY_ASSIGNMENTS = "role_assignments_json"

    private const val TAG_PREFIX = "[SWARM:"
    private const val TAG_SUFFIX = "]"

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun getAllAssignments(ctx: Context): Map<SwarmRole, String> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ASSIGNMENTS, "{}") ?: "{}"
        val obj = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        val map = LinkedHashMap<SwarmRole, String>()
        for (role in SwarmRole.entries) {
            val mid = obj.optString(role.id).trim()
            if (mid.isNotEmpty()) {
                map[role] = mid
            }
        }
        return map
    }

    fun getAssignedModelId(ctx: Context, role: SwarmRole): String? =
        getAllAssignments(ctx)[role]

    fun getRolesForModel(ctx: Context, modelId: String): Set<SwarmRole> {
        val all = getAllAssignments(ctx)
        return SwarmRole.entries.filterTo(LinkedHashSet()) { all[it] == modelId }
    }

    fun setRoleAssigned(ctx: Context, modelId: String, role: SwarmRole, assigned: Boolean) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ASSIGNMENTS, "{}") ?: "{}"
        val obj = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        if (assigned) {
            obj.put(role.id, modelId)
        } else if (obj.optString(role.id) == modelId) {
            obj.remove(role.id)
        }
        prefs.edit().putString(KEY_ASSIGNMENTS, obj.toString()).apply()
    }

    fun tagMessage(role: SwarmRole, content: String): String =
        "$TAG_PREFIX${role.id}$TAG_SUFFIX\n$content"

    fun parseRoleTag(raw: String): Pair<SwarmRole?, String> {
        if (!raw.startsWith(TAG_PREFIX)) return null to raw
        val end = raw.indexOf(TAG_SUFFIX, TAG_PREFIX.length)
        if (end < 0) return null to raw
        val role = SwarmRole.fromId(raw.substring(TAG_PREFIX.length, end).trim())
            ?: return null to raw
        val body = raw.substring(end + 1).trimStart('\n', '\r', ' ')
        return role to body
    }

    fun isPassVerdict(criticCleanText: String): Boolean {
        val trimmed = criticCleanText.trim().uppercase()
        if (trimmed == "PASS" || trimmed == "PASS.") return true
        return trimmed.length <= 24 && trimmed.startsWith("PASS") && !trimmed.contains("BUG")
    }

    fun stripThinkTags(raw: String): String {
        val start = raw.indexOf("<think>")
        if (start < 0) return raw.trim()
        val end = raw.indexOf("</think>", start + 7)
        if (end < 0) return raw.substring(0, start).trim()
        return (raw.substring(0, start) + raw.substring(end + 8)).trim()
    }
}
