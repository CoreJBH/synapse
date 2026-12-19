package com.corejbh.synapse.core

/** Tiny key/value surface so the store can be unit tested without Android. */
interface KVStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

data class ChatMessage(
    val id: Long,
    val role: String,       // "user" | "core"
    /** The bubble body. v0.6.8: natural language only — never the engine ledger. */
    val text: String,
    val scorePpm: Int = 0,
    val serial: Int = 0,
    val timeMs: Long = 0L,
    /**
     * v0.6.8 — the engine ledger for this turn (`learned=#4 · score=0.832 · …`),
     * kept as message detail shown only when the user expands it. Never the
     * bubble body. An optional 8th column in the v1 line format: older files
     * (7 columns) load with an empty meta, and older readers ignore the column.
     */
    val meta: String = "",
)

data class Conversation(
    val id: String,
    val title: String,
    val messages: List<ChatMessage>,
    val updatedAt: Long,
)

/**
 * Conversation history that survives an app restart.
 *
 * Stored as a compact line format (no JSON dependency, no Room): one block per
 * conversation, one line per message. Text newlines are escaped, so a message
 * can hold anything.
 */
class ChatStore(private val kv: KVStore) {

    private val items = mutableListOf<Conversation>()

    init {
        load()
    }

    fun conversations(): List<Conversation> = items.sortedByDescending { it.updatedAt }

    fun conversation(id: String?): Conversation? = items.firstOrNull { it.id == id }

    fun newConversation(now: Long = System.currentTimeMillis(), title: String = ""): Conversation {
        val conv = Conversation(
            id = "c" + now.toString(36) + items.size,
            title = title,
            messages = emptyList(),
            updatedAt = now,
        )
        items.add(conv)
        save()
        return conv
    }

    fun append(id: String, message: ChatMessage, now: Long = System.currentTimeMillis()) {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return
        val old = items[index]
        val messages = old.messages + message
        val title = if (old.title.isBlank() && message.role == "user") {
            message.text.take(28)
        } else {
            old.title
        }
        items[index] = old.copy(messages = messages, title = title, updatedAt = now)
        save()
    }

    fun delete(id: String) {
        items.removeAll { it.id == id }
        save()
    }

    fun clear() {
        items.clear()
        save()
    }

    fun transcript(conv: Conversation): String {
        val sb = StringBuilder()
        for (m in conv.messages) {
            sb.append(if (m.role == "user") "> " else "· ").append(m.text).append('\n')
        }
        return sb.toString()
    }

    // ------------------------------------------------------------- storage
    private fun escape(text: String): String =
        text.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")

    private fun unescape(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                when (text[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    else -> { sb.append(c); i++ }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    fun save() {
        val sb = StringBuilder("v1\n")
        for (c in items) {
            sb.append("C\t").append(c.id).append('\t').append(c.updatedAt).append('\t')
                .append(escape(c.title)).append('\n')
            for (m in c.messages) {
                sb.append("M\t").append(m.id).append('\t').append(m.role).append('\t')
                    .append(m.scorePpm).append('\t').append(m.serial).append('\t')
                    .append(m.timeMs).append('\t').append(escape(m.text))
                if (m.meta.isNotEmpty()) sb.append('\t').append(escape(m.meta))
                sb.append('\n')
            }
        }
        kv.putString(KEY, sb.toString())
    }

    private fun load() {
        val raw = kv.getString(KEY) ?: return
        if (!raw.startsWith("v1\n")) return
        var conv: Conversation? = null
        val parsed = mutableListOf<Conversation>()
        for (line in raw.substring(3).split('\n')) {
            if (line.isEmpty()) continue
            val parts = line.split('\t')
            if (parts[0] == "C" && parts.size >= 4) {
                conv?.let { parsed.add(it) }
                conv = Conversation(
                    id = parts[1],
                    title = unescape(parts[3]),
                    messages = emptyList(),
                    updatedAt = parts[2].toLongOrNull() ?: 0L,
                )
            } else if (parts[0] == "M" && parts.size >= 7 && conv != null) {
                conv = conv.copy(
                    messages = conv.messages + ChatMessage(
                        id = parts[1].toLongOrNull() ?: 0L,
                        role = parts[2],
                        scorePpm = parts[3].toIntOrNull() ?: 0,
                        serial = parts[4].toIntOrNull() ?: 0,
                        timeMs = parts[5].toLongOrNull() ?: 0L,
                        text = unescape(parts[6]),
                        meta = parts.getOrNull(7)?.let { unescape(it) } ?: "",
                    )
                )
            }
        }
        conv?.let { parsed.add(it) }
        items.clear()
        items.addAll(parsed)
    }

    companion object {
        private const val KEY = "synapse.chat.v1"
    }
}
