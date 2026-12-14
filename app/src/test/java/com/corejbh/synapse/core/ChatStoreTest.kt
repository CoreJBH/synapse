package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** History must survive an app restart: same store, same bytes, same messages. */
class ChatStoreTest {

    private class MemKV : KVStore {
        val map = mutableMapOf<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
        }
    }

    @Test
    fun conversationsSurviveReload() {
        val kv = MemKV()
        val store = ChatStore(kv)
        val conv = store.newConversation(now = 1_000L)
        store.append(conv.id, ChatMessage(1L, "user", "내 강아지 이름은 콩이야", timeMs = 1_001L), 1_001L)
        store.append(
            conv.id,
            ChatMessage(2L, "core", "Learned memory #1 · LTP 10 / LTD 4", 640_000, 1, 1_002L),
            1_002L,
        )

        val reopened = ChatStore(kv)
        val restored = reopened.conversation(conv.id)
        assertNotNull(restored)
        assertEquals(2, restored!!.messages.size)
        assertEquals("내 강아지 이름은 콩이야", restored.messages[0].text)
        assertEquals(640_000, restored.messages[1].scorePpm)
        assertEquals(1, restored.messages[1].serial)
        assertEquals("내 강아지 이름은 콩이야", restored.title)
    }

    @Test
    fun newlinesAndTabsRoundTrip() {
        val kv = MemKV()
        val store = ChatStore(kv)
        val conv = store.newConversation(now = 5L)
        store.append(conv.id, ChatMessage(1L, "user", "line1\nline2\ttab\\slash", timeMs = 5L), 5L)

        val reopened = ChatStore(kv)
        assertEquals(
            "line1\nline2\ttab\\slash",
            reopened.conversation(conv.id)!!.messages[0].text,
        )
    }

    @Test
    fun deleteRemovesOnlyThatConversation() {
        val kv = MemKV()
        val store = ChatStore(kv)
        val a = store.newConversation(now = 10L)
        val b = store.newConversation(now = 20L)
        store.delete(a.id)
        assertEquals(1, store.conversations().size)
        assertEquals(b.id, store.conversations()[0].id)
        assertEquals(1, ChatStore(kv).conversations().size)
    }

    @Test
    fun emptyStoreLoadsNothing() {
        val store = ChatStore(MemKV())
        assertTrue(store.conversations().isEmpty())
    }

    @Test
    fun gateResultParsesNativeIntArray() {
        // 36 Stage 0/1 ints, then the 21 Stage 2 (reservoir) ints the bridge
        // appends. Keeping the whole array here is the point: a shifted index
        // would fail this test instead of the phone.
        val raw = intArrayOf(
            1, 3, 2, 0, 0, 0, 10000, 0, 0, 4242, 777, 777, 0, 10, 10, 0, 0, 100, 90, 1,
            1, 2, 0, 1, 1, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            /* resPass */ 1, /* repro */ 2, /* parity */ 1, /* neon */ 1,
            /* steps */ 10000, /* rate */ 21255, /* min */ 20082, /* max */ 24152,
            /* silent */ 0, /* dropped */ 0, /* sat */ 0, /* orderSep */ 10,
            /* orderPairs */ 10, /* rho */ 900436, /* rhoVerify */ 900421,
            /* ei */ 1034, /* dale */ 1, /* isolation */ 1, /* stage1 */ 1,
            /* telemetry */ 1, /* arena */ 159856,
        )
        val g = GateResult.from(raw)
        assertTrue(g.pass)
        assertEquals(2, g.reproIdentical)
        assertEquals(10000, g.steps)
        assertEquals(777, g.overflowDropped)
        assertEquals(777, g.overflowBuffer)
        assertEquals(10, g.recallAfter)
        assertEquals(10, g.recallAfterReload)
        assertEquals(1, g.memoryCount)
        assertTrue(g.hdcPass)
        assertEquals(2, g.hdcReproIdentical)
        assertEquals(1, g.hdcLtmUsed)
        assertEquals(1, g.hdcPromotions)
        assertTrue(g.hdcNoveltyOk && g.hdcConsolidateOk && g.hdcEvictOk)
        assertTrue(g.hdcPersistOk && g.hdcAblationOk && g.hdcIntegrationOk)
        assertTrue(g.hdcBoundaryOk && g.hdcDotParityOk && g.hdcArenaOk && g.hdcCorruptOk)
        assertTrue(g.resPass)
        assertEquals(10, g.resOrderSeparated)
        assertEquals(900436, g.resRhoPpm)
        assertEquals(159856, g.resArenaBytes)
        assertTrue(g.resBufferIsolationOk && g.resTelemetryOk)
    }
}
