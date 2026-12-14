package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Raw numbers must read the same way the C++ core prints them. */
class FormatTest {

    @Test
    fun microVoltsToMilliVolts() {
        assertEquals("-70.000", com.corejbh.synapse.ui.microVoltsToMv(-70000))
        assertEquals("-50.000", com.corejbh.synapse.ui.microVoltsToMv(-50000))
        assertEquals("0.250", com.corejbh.synapse.ui.microVoltsToMv(250))
        assertEquals("-0.001", com.corejbh.synapse.ui.microVoltsToMv(-1))
    }

    @Test
    fun similarityPpm() {
        assertEquals("0.000", com.corejbh.synapse.ui.ppmToString(0))
        assertEquals("1.000", com.corejbh.synapse.ui.ppmToString(1_000_000))
        assertEquals("0.623", com.corejbh.synapse.ui.ppmToString(623_456))
        assertEquals("1.000", com.corejbh.synapse.ui.ppmToString(2_000_000))
    }

    @Test
    fun signedSimilarityKeepsTheNegativeSide() {
        // The HDC cosine can be negative; -9,765 ppm is the measured value of
        // "비트코인 시세 알려줘" against the taught dog fact.
        assertEquals("-0.009", com.corejbh.synapse.ui.signedPpmToString(-9_765))
        assertEquals("0.000", com.corejbh.synapse.ui.signedPpmToString(0))
        assertEquals("0.439", com.corejbh.synapse.ui.signedPpmToString(439_453))
        assertEquals("1.000", com.corejbh.synapse.ui.signedPpmToString(1_000_000))
    }

    @Test
    fun groupedCounters() {
        assertEquals("0", com.corejbh.synapse.ui.groupDigits(0))
        assertEquals("999", com.corejbh.synapse.ui.groupDigits(999))
        assertEquals("1,000", com.corejbh.synapse.ui.groupDigits(1000))
        assertEquals("1,234,567", com.corejbh.synapse.ui.groupDigits(1_234_567))
    }

    @Test
    fun fixtureMirrorsTheCppCase() {
        // Same fact and same ten cues as synapse::qaCase() in snn_core.cpp.
        assertEquals("내 강아지 이름은 콩이야", Fixtures.TAUGHT)
        assertEquals(10, Fixtures.cues.size)
        assertEquals(10, Fixtures.unrelated.size)
        assertEquals("강아지 이름이 뭐야?", Fixtures.cues[0])
        assertEquals("노래 추천해줘", Fixtures.unrelated[9])
    }
}
