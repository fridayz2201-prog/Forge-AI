package com.forgeai.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ForgeSkill(
    val id: String,
    val name: String,
    val description: String,
    val instruction: String,
    val triggers: String = "",
    val enabled: Boolean = false,
    val isBuiltIn: Boolean = false
)

/**
 * Lightweight progressive-disclosure agent skills manager for FORGE AI.
 * Stores all 8 built-in skills + user-added custom skills in SharedPreferences.
 * Injects at most 2 compact skill rules per turn so Snapdragon 732G stays fast.
 */
object ForgeSkills {

    private const val PREFS = "forge_skills_prefs"
    private const val KEY_TOGGLES = "built_in_toggles_json"
    private const val KEY_CUSTOM = "custom_skills_json"

    val BUILT_IN_SKILLS: List<ForgeSkill> = listOf(
        ForgeSkill(
            id = "caveman",
            name = "caveman",
            description = "Ultra-short, blunt replies with no filler words. Saves tokens so your phone answers faster.",
            instruction = "Be ultra-brief. No filler words.",
            triggers = "",
            enabled = true,
            isBuiltIn = true
        ),
        ForgeSkill(
            id = "i-have-adhd",
            name = "i-have-adhd",
            description = "Formats answers into short, scannable lines and clear steps that are easy to read on a phone.",
            instruction = "Use short lines and clear bullets.",
            triggers = "",
            enabled = true,
            isBuiltIn = true
        ),
        ForgeSkill(
            id = "systematic-debugging",
            name = "systematic-debugging",
            description = "Finds the real root cause step by step before guessing a fix. Best for Termux, code, and app errors.",
            instruction = "Find root cause before guessing fix; check evidence first.",
            triggers = "error,bug,crash,fail,failed,why,fix,broken,gak bisa,rusak",
            enabled = false,
            isBuiltIn = true
        ),
        ForgeSkill(
            id = "writing-plans",
            name = "writing-plans",
            description = "Breaks big tasks into a short numbered plan with exact steps and checks before starting.",
            instruction = "Write short numbered steps with verification checks.",
            triggers = "plan,build,make,create,steps,roadmap,rencana,buat,bikin",
            enabled = false,
            isBuiltIn = true
        ),
        ForgeSkill(
            id = "verification-before-completion",
            name = "verification-before-completion",
            description = "Double-checks proof that a command or fix actually worked before claiming it is done.",
            instruction = "Verify real proof before saying done.",
            triggers = "verify,check,test,done,fixed,confirm,cek,pastikan",
            enabled = false,
            isBuiltIn = true
        ),
        ForgeSkill(
            id = "humanizer",
            name = "humanizer",
            description = "Rewrites stiff, robotic AI text into natural human language that sounds like a real person.",
            instruction = "Write naturally like a human; avoid robotic AI phrases.",
            triggers = "rewrite,humanize,email,message,post,caption,reply,tulis,pesan",
            enabled = false,
            isBuiltIn = true
        ),
        ForgeSkill(
            id = "skill-creator",
            name = "skill-creator",
            description = "Follows the open SKILL.md format to help you draft clean, compact reusable skills for FORGE.",
            instruction = "Draft skills with name, short triggers, and a 1-line rule.",
            triggers = "skill,prompt,instruction,agent rule,aturan",
            enabled = false,
            isBuiltIn = true
        ),
        ForgeSkill(
            id = "context-mode",
            name = "context-mode",
            description = "Keeps outputs and summaries compact so conversations stay fast inside the 1024 context window.",
            instruction = "Keep output compact; trim long details.",
            triggers = "",
            enabled = true,
            isBuiltIn = true
        )
    )

    fun loadAll(ctx: Context): List<ForgeSkill> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val toggles = runCatching {
            JSONObject(prefs.getString(KEY_TOGGLES, "{}") ?: "{}")
        }.getOrDefault(JSONObject())
        val builtIn = BUILT_IN_SKILLS.map { s ->
            if (toggles.has(s.id)) s.copy(enabled = toggles.optBoolean(s.id, s.enabled)) else s
        }
        val customArr = runCatching {
            JSONArray(prefs.getString(KEY_CUSTOM, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        val custom = ArrayList<ForgeSkill>(customArr.length())
        for (i in 0 until customArr.length()) {
            val o = customArr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) continue
            custom.add(
                ForgeSkill(
                    id = id,
                    name = name,
                    description = o.optString("description").trim(),
                    instruction = o.optString("instruction").trim(),
                    triggers = o.optString("triggers").trim(),
                    enabled = o.optBoolean("enabled", true),
                    isBuiltIn = false
                )
            )
        }
        return builtIn + custom
    }

    fun setEnabled(ctx: Context, skill: ForgeSkill, enabled: Boolean) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (skill.isBuiltIn) {
            val toggles = runCatching {
                JSONObject(prefs.getString(KEY_TOGGLES, "{}") ?: "{}")
            }.getOrDefault(JSONObject())
            toggles.put(skill.id, enabled)
            prefs.edit().putString(KEY_TOGGLES, toggles.toString()).apply()
        } else {
            val arr = runCatching {
                JSONArray(prefs.getString(KEY_CUSTOM, "[]") ?: "[]")
            }.getOrDefault(JSONArray())
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == skill.id) o.put("enabled", enabled)
                out.put(o)
            }
            prefs.edit().putString(KEY_CUSTOM, out.toString()).apply()
        }
    }

    fun addCustomSkill(
        ctx: Context,
        name: String,
        description: String,
        instruction: String,
        triggers: String = ""
    ): ForgeSkill? {
        val cleanName = name.trim()
        val cleanInst = instruction.trim()
        if (cleanName.isEmpty() || cleanInst.isEmpty()) return null
        val skill = ForgeSkill(
            id = "custom_${System.currentTimeMillis()}",
            name = cleanName,
            description = description.trim().ifEmpty { cleanInst },
            instruction = cleanInst.take(140),
            triggers = triggers.trim(),
            enabled = true,
            isBuiltIn = false
        )
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching {
            JSONArray(prefs.getString(KEY_CUSTOM, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        arr.put(
            JSONObject()
                .put("id", skill.id)
                .put("name", skill.name)
                .put("description", skill.description)
                .put("instruction", skill.instruction)
                .put("triggers", skill.triggers)
                .put("enabled", skill.enabled)
        )
        prefs.edit().putString(KEY_CUSTOM, arr.toString()).apply()
        return skill
    }

    fun deleteCustomSkill(ctx: Context, id: String) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching {
            JSONArray(prefs.getString(KEY_CUSTOM, "[]") ?: "[]")
        }.getOrDefault(JSONArray())
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") != id) out.put(o)
        }
        prefs.edit().putString(KEY_CUSTOM, out.toString()).apply()
    }

    /**
     * Progressive disclosure: returns a tiny bracketed hint with at most 2 matching enabled skills.
     * Prioritizes keyword-matched skills over always-on skills so total overhead stays <30 tokens.
     */
    fun buildActiveSkillTag(ctx: Context, userQuery: String): String {
        val enabled = loadAll(ctx).filter { it.enabled && it.instruction.isNotBlank() }
        if (enabled.isEmpty()) return ""
        val q = userQuery.lowercase(Locale.getDefault())
        val matched = ArrayList<ForgeSkill>(2)
        val alwaysOn = ArrayList<ForgeSkill>(3)
        for (s in enabled) {
            val trig = s.triggers.trim()
            if (trig.isEmpty()) {
                alwaysOn.add(s)
            } else if (trig.split(',').any { t ->
                    val k = t.trim().lowercase(Locale.getDefault())
                    k.isNotEmpty() && q.contains(k)
                }
            ) {
                matched.add(s)
            }
        }
        val chosen = (matched + alwaysOn).distinctBy { it.id }.take(2)
        if (chosen.isEmpty()) return ""
        val body = chosen.joinToString(" | ") { it.instruction }.take(130)
        return "[S: $body]"
    }
}
