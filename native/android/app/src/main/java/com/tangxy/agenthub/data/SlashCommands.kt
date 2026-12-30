package com.tangxy.agenthub.data

import org.json.JSONArray
import org.json.JSONObject

/** One slash command row from `commands.catalog` (name keeps its leading `/`). */
data class SlashCommand(val name: String, val desc: String)

/** How a sent `/...` text is handled before touching the network. */
sealed interface SlashParse {
    data object NotSlash : SlashParse
    data object New : SlashParse
    data object Stop : SlashParse
    data class Compress(val focus: String?) : SlashParse
    data class Dispatch(val name: String, val arg: String?) : SlashParse
}

/** Client-side classification of a `command.dispatch` result (protocol-v2 §4.3). */
sealed interface SlashResult {
    data class Alias(val target: String) : SlashResult
    data class Prefill(val message: String) : SlashResult
    data class Send(val message: String) : SlashResult
    data class Local(val text: String) : SlashResult
    data object Empty : SlashResult
}

/** In-memory catalog cache (per host/profile/session), lost on process death. */
class SlashCatalogCache {
    private val values = HashMap<String, List<SlashCommand>>()

    fun get(key: String): List<SlashCommand>? = values[key]?.takeIf { it.isNotEmpty() }

    fun put(key: String, list: List<SlashCommand>) {
        if (list.isNotEmpty()) values[key] = list
    }

    fun clear() = values.clear()
}

/**
 * Pure-Kotlin M12 slash command logic: catalog parsing, completion filtering/picking,
 * slash parsing and `command.dispatch` result classification. Mirrors Web `store.ts:3775-3872`
 * and `loadSlashCatalog` (`store.ts:4312-4334`), plus Web `ChatScreen.tsx` completion rules.
 */
object SlashCommands {
    const val CATALOG_TIMEOUT_MS = 12_000L
    const val DISPATCH_TIMEOUT_MS = 20_000L
    const val MAX_SUGGESTIONS = 8
    private const val MAX_DESC = 60
    private val SLASH_RE = Regex("^/(\\S+)(?:\\s+([\\s\\S]*))?$")
    private val WS_RE = Regex("\\s+")
    private val UNSUPPORTED_RE = Regex(
        "unsupported|unknown|not[_ ]?found|invalid.*method|not[_ ]?allowed|rpc_not_allowed|-32601|未知命令|不支持"
    )

    fun cacheKey(hostId: String, profile: String, sessionId: String): String =
        "$hostId|$profile|$sessionId"

    /** Params for `commands.catalog {session_id?, profile}` (blank values omitted). */
    fun catalogParams(sessionId: String?, profile: String?): JSONObject {
        val p = JSONObject()
        val sid = sessionId?.trim().orEmpty()
        if (sid.isNotEmpty()) p.put("session_id", sid)
        val prof = profile?.trim().orEmpty()
        if (prof.isNotEmpty()) p.put("profile", prof)
        return p
    }

    /**
     * Params for `command.dispatch {name:"/cmd", arg?, session_id?, profile}`.
     * A blank arg is omitted on purpose: the real gateway rejects an explicit null/empty
     * `arg` with `invalid_params`.
     */
    fun dispatchParams(name: String, arg: String?, sessionId: String?, profile: String?): JSONObject {
        val p = JSONObject().put("name", normalizeName(name))
        val a = arg?.trim().orEmpty()
        if (a.isNotEmpty()) p.put("arg", a)
        val sid = sessionId?.trim().orEmpty()
        if (sid.isNotEmpty()) p.put("session_id", sid)
        val prof = profile?.trim().orEmpty()
        if (prof.isNotEmpty()) p.put("profile", prof)
        return p
    }

    /**
     * Parse `commands.catalog` result: pairs from `categories[].pairs[]`; only when those yield
     * nothing, fall back to top-level `pairs[]` (Web parity). Pairs may be `[name, desc]` arrays
     * or `{name, desc|description}` objects. Names are normalized to a leading `/`, duplicates
     * dropped (first wins), whitespace collapsed and desc capped at 60 chars.
     */
    fun parseCatalog(res: JSONObject?): List<SlashCommand> {
        if (res == null) return emptyList()
        val raw = ArrayList<Any?>()
        val cats = res.optJSONArray("categories")
        if (cats != null) {
            for (i in 0 until cats.length()) {
                val c = cats.optJSONObject(i) ?: continue
                val pairs = c.optJSONArray("pairs") ?: continue
                for (j in 0 until pairs.length()) raw.add(pairs.opt(j))
            }
        }
        if (raw.isEmpty()) {
            val top = res.optJSONArray("pairs")
            if (top != null) for (j in 0 until top.length()) raw.add(top.opt(j))
        }
        val seen = HashSet<String>()
        val out = ArrayList<SlashCommand>()
        for (p in raw) {
            var name = ""
            var desc = ""
            when (p) {
                is JSONArray -> {
                    name = textOf(p.opt(0))
                    if (p.length() > 1) desc = textOf(p.opt(1))
                }
                is JSONObject -> {
                    name = firstNonBlank(textOf(p.opt("name")), textOf(p.opt("command")))
                    desc = firstNonBlank(
                        textOf(p.opt("desc")),
                        textOf(p.opt("description")),
                        textOf(p.opt("summary")),
                    )
                }
                is String -> name = p
            }
            name = normalizeName(name)
            if (name.isEmpty() || name == "/" || seen.contains(name)) continue
            seen.add(name)
            desc = WS_RE.replace(desc, " ").trim().take(MAX_DESC)
            out.add(SlashCommand(name, desc))
        }
        return out
    }

    /** Completion query: only when the raw input starts with `/` and has no whitespace. */
    fun completionQuery(text: String): String? {
        if (!text.startsWith("/")) return null
        if (text.any { it.isWhitespace() }) return null
        return text.substring(1).lowercase()
    }

    /** Filtered, capped completion rows for the current input (empty when not completing). */
    fun suggestions(commands: List<SlashCommand>, text: String): List<SlashCommand> {
        val q = completionQuery(text) ?: return emptyList()
        return commands.asSequence()
            .filter { it.name.removePrefix("/").lowercase().startsWith(q) }
            .take(MAX_SUGGESTIONS)
            .toList()
    }

    /** Text placed into the input after picking a completion row. */
    fun pickFill(cmd: SlashCommand): String = normalizeName(cmd.name) + " "

    /** Web: only a single-line slash text without attachments is treated as a slash command. */
    fun isSlashSubmission(text: String, attachmentCount: Int): Boolean {
        val t = text.trim()
        return t.startsWith("/") && !t.contains('\n') && attachmentCount == 0
    }

    /** Parse a sent slash text. Returns [SlashParse.NotSlash] when it is not `/name [arg]`. */
    fun parse(text: String): SlashParse {
        val m = SLASH_RE.matchEntire(text.trim()) ?: return SlashParse.NotSlash
        val name = m.groupValues[1]
        val arg = m.groupValues.getOrNull(2)?.trim().orEmpty().takeIf { it.isNotEmpty() }
        return when (name) {
            "new" -> SlashParse.New
            "stop" -> SlashParse.Stop
            "compress", "compact" -> SlashParse.Compress(arg)
            else -> SlashParse.Dispatch("/$name", arg)
        }
    }

    /**
     * Classify a `command.dispatch` result:
     * alias(target) → prefill(message) → send/skill(message) → local output/notice/message.
     * Only `send`/`skill` trigger the normal send pipeline; every other message/output/notice
     * stays local and is shown as an assistant bubble without sending.
     */
    fun classifyDispatch(res: JSONObject?): SlashResult {
        if (res == null) return SlashResult.Empty
        val type = textOf(res.opt("type")).trim()
        val message = textOf(res.opt("message"))
        val target = textOf(res.opt("target"))
        val output = textOf(res.opt("output"))
        val notice = textOf(res.opt("notice"))
        if (type == "alias" && target.isNotBlank()) return SlashResult.Alias(normalizeName(target))
        if (type == "prefill" && message.isNotBlank()) return SlashResult.Prefill(message)
        if ((type == "send" || type == "skill") && message.isNotBlank()) return SlashResult.Send(message)
        val out = output.ifBlank { notice }.ifBlank { message }
        if (out.isNotBlank()) return SlashResult.Local(out)
        return SlashResult.Empty
    }

    /**
     * True when a dispatch error means "command not known / method not supported" and the caller
     * should fall back to sending the text as an ordinary message. Real gateway uses 4001 with
     * `unsupported_command`; Hub policy uses -32601 `rpc_not_allowed`.
     */
    fun isUnsupported(code: Int?, reason: String?, message: String?): Boolean {
        if (code == -32601) return true
        val s = buildString {
            if (!message.isNullOrBlank()) append(message)
            append(' ')
            if (!reason.isNullOrBlank()) append(reason)
        }.lowercase()
        return UNSUPPORTED_RE.containsMatchIn(s)
    }

    private fun normalizeName(raw: String): String {
        val n = raw.trim()
        if (n.isEmpty()) return ""
        return if (n.startsWith("/")) n else "/$n"
    }

    private fun firstNonBlank(vararg values: String): String = values.firstOrNull { it.isNotBlank() } ?: ""

    private fun textOf(v: Any?): String = when (v) {
        null, JSONObject.NULL -> ""
        is String -> v
        else -> v.toString()
    }
}
