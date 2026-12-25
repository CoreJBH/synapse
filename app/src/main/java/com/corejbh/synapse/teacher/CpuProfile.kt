package com.corejbh.synapse.teacher

import java.io.File

/**
 * What this phone's processor can do, and how much of it an answer may use.
 *
 * One build for every arm64 phone since Android 8 uses none of the matrix instructions
 * newer phones have. Every multiplication is done the long way, which is slow and, worse
 * on a phone, warm. So the engine is built three times and the right one is chosen here,
 * while the app runs: a phone that lacks an instruction never gets a library that
 * contains it. (The same arrangement as Coradian's, whose engine this is.)
 *
 * Everything is a pure function of two system files, so the choice for a given phone is
 * covered by unit tests and not only by owning the phone.
 */
object CpuProfile {

    /** The builds of the engine, best first. The last one runs everywhere. */
    enum class Engine(val library: String, val label: String, val needs: Set<String>) {
        I8MM("synapse_llama_i8mm", "i8mm", setOf("asimddp", "i8mm", "fphp", "asimdhp")),
        DOTPROD("synapse_llama_dotprod", "dotprod", setOf("asimddp")),
        BASE("synapse_llama", "base", emptySet())
    }

    /**
     * The instruction names every core has, from `/proc/cpuinfo`.
     *
     * A phone mixes core types and a thread may be moved between them, so a feature
     * counts only when each `Features` line names it.
     */
    fun features(cpuinfo: String): Set<String> =
        cpuinfo.lineSequence()
            .filter { it.substringBefore(':').trim().equals("Features", ignoreCase = true) }
            .map { line -> line.substringAfter(':').trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet() }
            .reduceOrNull { all, core -> all intersect core }
            .orEmpty()

    /** The engines this processor can run, best first; [Engine.BASE] is always there. */
    fun engines(features: Set<String>): List<Engine> =
        Engine.entries.filter { features.containsAll(it.needs) }

    /**
     * The cores worth using, by number, from each core's top frequency.
     *
     * The threads of a step finish together, so one of them on a slow core makes the
     * others wait at full clock. Cores below [SLOW_CORE_SHARE] of the fastest one are
     * left to the rest of the phone. With no readable frequencies the answer is empty,
     * which means "do not choose".
     */
    fun fastCores(maxFrequencies: List<Long>): List<Int> {
        val top = maxFrequencies.maxOrNull() ?: return emptyList()
        if (top <= 0L || maxFrequencies.any { it <= 0L }) return emptyList()
        val fast = maxFrequencies.indices.filter { maxFrequencies[it] >= top * SLOW_CORE_SHARE }
        return if (fast.size >= MIN_THREADS) fast else emptyList()
    }

    /**
     * How many threads to use. Writing an answer waits for memory most of the time: a
     * fourth core adds heat and hardly any words, and nobody is waiting for a quiz.
     */
    fun threads(cores: Int, fastCores: Int): Int =
        minOf(cores - 1, if (fastCores > 0) fastCores else cores - 1).coerceIn(MIN_THREADS, MAX_THREADS)

    // ------------------------------------------------------------ this phone

    val engines: List<Engine> by lazy { engines(features(read("/proc/cpuinfo"))) }

    val fastCores: List<Int> by lazy {
        val count = Runtime.getRuntime().availableProcessors()
        fastCores((0 until count).map { core ->
            read("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").trim().toLongOrNull() ?: 0L
        })
    }

    val threads: Int by lazy { threads(Runtime.getRuntime().availableProcessors(), fastCores.size) }

    private fun read(path: String): String = try {
        File(path).readText()
    } catch (_: Exception) {
        ""
    }

    const val MIN_THREADS = 2
    const val MAX_THREADS = 3
    const val SLOW_CORE_SHARE = 0.7
}
