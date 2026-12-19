package com.corejbh.synapse.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.6.9 — Kaya's three QA criteria for the `0.6.8-teacher` Chat bug ("마"
 * showed the user bubble and no reply):
 *
 *  1. the user bubble shows immediately, before the async turn finishes;
 *  2. switching Chat → Lab → Chat (the composition scope is cancelled) does not
 *     cancel the turn — the reply still lands in `ChatStore` and `sending`
 *     stays accurate;
 *  3. an unexpected non-cancellation `Throwable` appends a clean fallback reply
 *     and always clears `sending`.
 */
class ChatSendCoordinatorTest {

    private class MemKV : KVStore {
        val map = mutableMapOf<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
        }
    }

    /** The sentences of `res/values-ko/strings.xml`, mirrored for the JVM. */
    private class KoreanSendStrings : ChatSendStrings {
        override fun echo(text: String) = "에코 (코어 스텝 없음): $text"
        override fun turnFailed() = "이번 턴을 처리하다 문제가 생겼어요. 다시 시도해 주세요."
    }

    private val strings = KoreanSendStrings()

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun newCoordinator(
        store: ChatStore,
        scope: CoroutineScope,
        runner: ChatTurnRunner,
        clock: () -> Long = { 5_000L },
    ) = ChatSendCoordinator(store, scope, strings, runner, clock)

    private fun awaitSettled(coordinator: ChatSendCoordinator, id: String) {
        val deadline = System.currentTimeMillis() + 3_000
        while (coordinator.isSending(id)) {
            check(System.currentTimeMillis() < deadline) { "send did not settle for $id" }
            Thread.sleep(5)
        }
    }

    // ---------------------------------------------------- criterion 1

    @Test
    fun theUserBubbleIsShownBeforeTheTurnFinishes() {
        val store = ChatStore(MemKV())
        val conv = store.newConversation(now = 1_000L)
        val gate = CompletableDeferred<ChatTurnReply>()
        val coordinator = newCoordinator(store, scope(), ChatTurnRunner { gate.await() })
        val revisionBefore = coordinator.revision.value

        assertTrue(coordinator.send(conv.id, "  마  "))

        // Synchronously — the runner is still blocked on `gate`:
        val immediate = store.conversation(conv.id)!!.messages
        assertEquals(1, immediate.size)
        assertEquals("user", immediate[0].role)
        assertEquals("마", immediate[0].text)
        assertTrue("sending is set while the turn is in flight", coordinator.isSending(conv.id))
        assertEquals(setOf(conv.id), coordinator.sending.value)
        assertTrue(
            "revision bumps so ChatScreen refreshes the bubble at once",
            coordinator.revision.value > revisionBefore,
        )

        // The turn finishes later: the reply lands in the store and sending clears.
        gate.complete(ChatTurnReply("기억할게요: 마", scorePpm = 832_000, serial = 3, meta = "learned=#3"))
        awaitSettled(coordinator, conv.id)

        val after = store.conversation(conv.id)!!.messages
        assertEquals(2, after.size)
        assertEquals("core", after[1].role)
        assertEquals("기억할게요: 마", after[1].text)
        assertEquals(832_000, after[1].scorePpm)
        assertEquals(3, after[1].serial)
        assertEquals("learned=#3", after[1].meta)
        assertTrue("message ids stay strictly increasing", after[1].id > after[0].id)
        assertFalse(coordinator.isSending(conv.id))
        assertTrue(coordinator.sending.value.isEmpty())
    }

    // ---------------------------------------------------- criterion 2

    @Test
    fun leavingAndReturningToChatDoesNotCancelTheTurn() {
        val store = ChatStore(MemKV())
        val conv = store.newConversation(now = 1_000L)
        val gate = CompletableDeferred<ChatTurnReply>()
        val appScope = scope()
        val coordinator = newCoordinator(store, appScope, ChatTurnRunner { gate.await() })

        // ChatScreen's composition scope (like rememberCoroutineScope): the screen
        // collects the coordinator's state from it. Chat → Lab cancels this scope.
        val uiScope = scope()
        val observer = uiScope.launch { coordinator.revision.collect { } }
        val sendingObserver = uiScope.launch { coordinator.sending.collect { } }

        assertTrue(coordinator.send(conv.id, "마"))
        assertTrue(observer.isActive)
        assertTrue(sendingObserver.isActive)
        assertTrue(coordinator.isSending(conv.id))

        // Chat → Lab: the Chat composition goes away mid-flight.
        uiScope.cancel()
        assertFalse(observer.isActive)
        assertFalse(sendingObserver.isActive)

        // The coordinator's own state is untouched: still sending, one user bubble.
        assertTrue("sending must not be lost by a tab switch", coordinator.isSending(conv.id))
        assertEquals(setOf(conv.id), coordinator.sending.value)
        assertEquals(1, store.conversation(conv.id)!!.messages.size)

        // The turn completes anyway and writes the reply to ChatStore.
        gate.complete(ChatTurnReply("기억할게요: 마", meta = "learned=#1"))
        awaitSettled(coordinator, conv.id)

        val stored = store.conversation(conv.id)!!.messages
        assertEquals(2, stored.size)
        assertEquals("core", stored[1].role)
        assertEquals("기억할게요: 마", stored[1].text)
        assertFalse(coordinator.isSending(conv.id))
        assertTrue(coordinator.sending.value.isEmpty())

        // Returning to Chat remounts on the same store and sees both messages.
        val remounted = store.conversation(conv.id)!!.messages
        assertEquals(listOf("user", "core"), remounted.map { it.role })
    }

    @Test
    fun sendingIsPerConversationAndACancelledTurnClearsIt() {
        val store = ChatStore(MemKV())
        val a = store.newConversation(now = 1_000L)
        val b = store.newConversation(now = 2_000L)
        val gateA = CompletableDeferred<ChatTurnReply>()
        val gateB = CompletableDeferred<ChatTurnReply>()
        val coordinator = newCoordinator(
            store,
            scope(),
            ChatTurnRunner { text -> if (text == "first") gateA.await() else gateB.await() },
        )

        assertTrue(coordinator.send(a.id, "first"))
        assertFalse(
            "a second send in the same conversation is refused while one is in flight",
            coordinator.send(a.id, "again"),
        )
        assertEquals(1, store.conversation(a.id)!!.messages.size)
        assertTrue("another conversation can send at the same time", coordinator.send(b.id, "second"))
        assertEquals(setOf(a.id, b.id), coordinator.sending.value)

        gateA.complete(ChatTurnReply("답 A"))
        awaitSettled(coordinator, a.id)
        assertTrue("the other conversation is still sending", coordinator.isSending(b.id))
        assertEquals(2, store.conversation(a.id)!!.messages.size)

        gateB.complete(ChatTurnReply("답 B"))
        awaitSettled(coordinator, b.id)
        assertTrue(coordinator.sending.value.isEmpty())
        assertEquals(2, store.conversation(b.id)!!.messages.size)

        // Once settled, the same conversation accepts a new send.
        assertTrue(coordinator.send(a.id, "next"))
        awaitSettled(coordinator, a.id)
        assertEquals(4, store.conversation(a.id)!!.messages.size)
    }

    @Test
    fun aCancelledJobAppendsNoFallbackAndStillClearsSending() {
        val store = ChatStore(MemKV())
        val conv = store.newConversation(now = 1_000L)
        val gate = CompletableDeferred<ChatTurnReply>()
        val appJob = Job()
        val coordinator = newCoordinator(
            store,
            CoroutineScope(appJob + Dispatchers.Unconfined),
            ChatTurnRunner { gate.await() },
        )

        assertTrue(coordinator.send(conv.id, "마"))
        appJob.cancel()
        val deadline = System.currentTimeMillis() + 3_000
        while (coordinator.isSending(conv.id)) {
            check(System.currentTimeMillis() < deadline) { "cancelled send did not clear sending" }
            Thread.sleep(5)
        }

        // Cancellation is not a turn failure: no fallback bubble, sending cleared.
        val messages = store.conversation(conv.id)!!.messages
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].role)
        assertTrue(coordinator.sending.value.isEmpty())
    }

    // ---------------------------------------------------- criterion 3

    @Test
    fun anUnexpectedFailureAppendsAFriendlyFallbackAndClearsSending() {
        val store = ChatStore(MemKV())
        val conv = store.newConversation(now = 1_000L)
        val coordinator = newCoordinator(
            store,
            scope(),
            ChatTurnRunner {
                throw IllegalStateException("native prepare crashed\n  at synapse.cpp:42")
            },
        )

        assertTrue(coordinator.send(conv.id, "마"))
        awaitSettled(coordinator, conv.id)

        val messages = store.conversation(conv.id)!!.messages
        assertEquals(2, messages.size)
        assertEquals("user", messages[0].role)
        assertEquals("core", messages[1].role)

        // The bubble body is the clean sentence — no exception text, stacktrace
        // or telemetry dump.
        assertEquals(strings.turnFailed(), messages[1].text)
        for (bad in listOf("Exception", "crashed", "synapse.cpp", "LTP", "score=", "\n")) {
            assertFalse("fallback bubble leaked '$bad': ${messages[1].text}", messages[1].text.contains(bad))
        }
        // The error detail lives in meta only, one line, clipped.
        assertTrue(messages[1].meta.startsWith("error=IllegalStateException:"))
        assertFalse(messages[1].meta.contains("\n"))
        assertTrue(messages[1].meta.length <= "error=IllegalStateException: ".length + ChatSendCoordinator.MAX_ERROR_META_CHARS + 1)

        assertFalse("sending clears after a failure", coordinator.isSending(conv.id))
        assertTrue(coordinator.sending.value.isEmpty())

        // A failure must not block the next send.
        assertTrue(coordinator.send(conv.id, "다시"))
        awaitSettled(coordinator, conv.id)
        assertEquals(4, store.conversation(conv.id)!!.messages.size)
    }

    @Test
    fun anyThrowableIsCaughtNotOnlyRuntimeException() {
        val store = ChatStore(MemKV())
        val conv = store.newConversation(now = 1_000L)
        val coordinator = newCoordinator(
            store,
            scope(),
            ChatTurnRunner { throw AssertionError("engine invariant") },
        )

        assertTrue(coordinator.send(conv.id, "마"))
        awaitSettled(coordinator, conv.id)

        val messages = store.conversation(conv.id)!!.messages
        assertEquals(2, messages.size)
        assertEquals(strings.turnFailed(), messages[1].text)
        assertTrue(messages[1].meta.startsWith("error=AssertionError"))
        assertTrue(coordinator.sending.value.isEmpty())
    }

    // ---------------------------------------------------- the rest of the send path

    @Test
    fun echoModeRepliesWithoutCallingTheEngine() {
        val store = ChatStore(MemKV())
        val conv = store.newConversation(now = 1_000L)
        var engineCalls = 0
        val coordinator = newCoordinator(
            store,
            scope(),
            ChatTurnRunner {
                engineCalls++
                ChatTurnReply("should not be called")
            },
        )

        assertTrue(coordinator.send(conv.id, "마", modeSnn = false))
        awaitSettled(coordinator, conv.id)

        assertEquals(0, engineCalls)
        val messages = store.conversation(conv.id)!!.messages
        assertEquals(2, messages.size)
        assertEquals("에코 (코어 스텝 없음): 마", messages[1].text)
        assertEquals("", messages[1].meta)
    }

    @Test
    fun blankTextAndUnknownConversationDoNothing() {
        val store = ChatStore(MemKV())
        val conv = store.newConversation(now = 1_000L)
        var calls = 0
        val coordinator = newCoordinator(
            store,
            scope(),
            ChatTurnRunner {
                calls++
                ChatTurnReply("x")
            },
        )

        assertFalse(coordinator.send(conv.id, "   \n  "))
        assertFalse(coordinator.send("missing", "마"))
        assertTrue(store.conversation(conv.id)!!.messages.isEmpty())
        assertTrue(coordinator.sending.value.isEmpty())
        assertEquals(0, calls)
    }

    @Test
    fun theWiringKeepsTheSendOutOfTheChatComposition() {
        // Unit tests run with the app module as cwd (same as ChatReplyTest).
        val screen = File("src/main/java/com/corejbh/synapse/ui/ChatScreen.kt").readText()
        assertFalse("ChatScreen must not own the send scope", screen.contains("rememberCoroutineScope"))
        assertFalse("ChatScreen must not launch the turn itself", screen.contains("scope.launch"))
        assertTrue(screen.contains("coordinator.send("))
        assertTrue(screen.contains("coordinator.revision"))
        assertTrue(screen.contains("coordinator.sending"))

        val app = File("src/main/java/com/corejbh/synapse/ui/App.kt").readText()
        assertTrue(app.contains("app.chatSends"))
        assertTrue(app.contains("coordinator = chatSends"))

        val application = File("src/main/java/com/corejbh/synapse/SynapseApplication.kt").readText()
        assertTrue(application.contains("ChatSendCoordinator("))
        assertTrue(application.contains("chatTurnRunner("))

        val chatAdapter = File("src/main/java/com/corejbh/synapse/core/AndroidChat.kt").readText()
        assertTrue("the runner sends through ChatTurnFlow.prepare", chatAdapter.contains("ChatTurnFlow.prepare"))
        assertTrue("the runner calls the optional model outside the worker", chatAdapter.contains("ChatTurnFlow.finish"))
        assertTrue("the bubble body is reply.text", chatAdapter.contains("text = reply.text"))
        assertTrue("the ledger is stored as message meta", chatAdapter.contains("meta = prepared.detail"))

        for (locale in listOf("values", "values-ko", "values-ja")) {
            val xml = File("src/main/res/$locale/strings.xml").readText()
            assertTrue("$locale is missing chat_reply_error", xml.contains("name=\"chat_reply_error\""))
        }
    }
}
