package com.corejbh.synapse.core

import com.corejbh.synapse.teacher.CpuProfile
import com.corejbh.synapse.teacher.CpuProfile.Engine
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which engine a phone gets, and how many cores it may use. */
class CpuProfileTest {

    private fun core(vararg features: String) = "processor\t: 0\nFeatures\t: ${features.joinToString(" ")}\n"

    @Test
    fun aPhoneGetsOnlyWhatEveryCoreCanRun() {
        val new = arrayOf("fp", "asimd", "asimddp", "i8mm", "fphp", "asimdhp")
        assertEquals(Engine.entries, CpuProfile.engines(CpuProfile.features(core(*new) + core(*new))))
        // One old core is enough to rule the instructions out.
        val mixed = CpuProfile.features(core(*new) + core("fp", "asimd", "asimddp"))
        assertEquals(listOf(Engine.DOTPROD, Engine.BASE), CpuProfile.engines(mixed))
        assertEquals(listOf(Engine.BASE), CpuProfile.engines(CpuProfile.features("")))
    }

    @Test
    fun slowCoresAreLeftToTheRestOfThePhone() {
        val fast = CpuProfile.fastCores(listOf(2_000_000L, 2_000_000L, 3_000_000L, 3_000_000L, 3_300_000L))
        assertEquals(listOf(2, 3, 4), fast)
        assertEquals("unreadable means: do not choose", emptyList<Int>(), CpuProfile.fastCores(listOf(0L, 3_000_000L)))
    }

    @Test
    fun atMostThreeThreads() {
        assertEquals(3, CpuProfile.threads(cores = 8, fastCores = 6))
        assertEquals(2, CpuProfile.threads(cores = 8, fastCores = 2))
        assertEquals(3, CpuProfile.threads(cores = 8, fastCores = 0))
        assertEquals(2, CpuProfile.threads(cores = 2, fastCores = 0))
    }
}
