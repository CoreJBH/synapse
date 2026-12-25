package com.corejbh.synapse.core

/** One sentence Synapse may teach itself, with questions a person might ask about it. */
data class PackFact(
    val id: String,
    /** Where the fact was checked; the file's own header says what the short name stands for. */
    val source: String,
    val text: String,
    val questions: List<String>,
)

/**
 * The facts that ship with the app (`assets/facts_ko.tsv`).
 *
 * This is the only place new general knowledge comes from. The on-device model writes
 * questions; it is never asked for a fact, because a small model answers such a request
 * whether or not it knows.
 */
object FactPack {

    const val ASSET = "facts_ko.tsv"

    fun parse(tsv: String): List<PackFact> = tsv.lineSequence()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line ->
            val cells = line.split('\t')
            if (cells.size < 4) return@mapNotNull null
            PackFact(
                id = cells[0],
                source = cells[1],
                text = cells[2],
                questions = cells[3].split('|').map { it.trim() }.filter { it.isNotEmpty() },
            )
        }
        .toList()
}
