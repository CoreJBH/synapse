package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kaya's three device cases, as JVM rules:
 *
 *  ① an Auto Run borrows the foreground card and hands it back only to a switch
 *    the user already had on — a run must survive a swipe, and must not leave a
 *    card (or a service) behind when nobody asked for one;
 *  ② a denied notification permission never leaves the `Lab` toggle reading "on";
 *  ③ an app switch or channel turned off is the same refusal, pointed at settings.
 */
class BgTogglePolicyTest {

    // ---------------------------------------------------------------- case ②

    @Test
    fun case2AnUnaskedPermissionAsksBeforeAnythingStarts() {
        assertEquals(ToggleAction.ASK_THEN_START, BgTogglePolicy.decide(turnOn = true, access = NotificationAccess.ASK))
        // The switch must not be persisted on while the answer is unknown: that is
        // exactly the "on with an empty shade" state this fix removes.
        assertFalse(BgTogglePolicy.switchOn(ToggleAction.ASK_THEN_START))
    }

    @Test
    fun case2ADeniedPermissionRefusesAndKeepsTheSwitchOff() {
        // A fresh install, dialog up, "Don't allow": asked, no rationale, not granted.
        val afterDenial = NotificationGate.judge(
            sdkInt = 33,
            permissionGranted = false,
            rationaleVisible = false,
            askedBefore = true,
            appNotificationsEnabled = true,
            channelBlocked = false,
        )
        assertEquals(NotificationAccess.BLOCKED, afterDenial)
        val action = BgTogglePolicy.decide(turnOn = true, access = afterDenial)
        assertEquals(ToggleAction.REFUSE, action)
        assertFalse(BgTogglePolicy.switchOn(action))
    }

    @Test
    fun case2OnlyARealGrantLeavesTheSwitchOn() {
        // The whole table, so no future state can quietly start a card-less service.
        for (access in NotificationAccess.values()) {
            for (turnOn in listOf(true, false)) {
                val action = BgTogglePolicy.decide(turnOn, access)
                val on = BgTogglePolicy.switchOn(action)
                if (on) {
                    assertEquals("only a grant may persist on: $access", NotificationAccess.GRANTED, access)
                    assertEquals(ToggleAction.START, action)
                }
            }
        }
        assertEquals(ToggleAction.STOP, BgTogglePolicy.decide(turnOn = false, access = NotificationAccess.GRANTED))
        assertEquals(ToggleAction.START, BgTogglePolicy.decide(turnOn = true, access = NotificationAccess.GRANTED))
    }

    // ---------------------------------------------------------------- case ③

    @Test
    fun case3AChannelTurnedOffIsBlockedEvenWithThePermission() {
        val access = NotificationGate.judge(
            sdkInt = 33,
            permissionGranted = true,
            rationaleVisible = false,
            askedBefore = true,
            appNotificationsEnabled = true,
            channelBlocked = true,
        )
        assertEquals(NotificationAccess.BLOCKED, access)
        assertEquals(ToggleAction.REFUSE, BgTogglePolicy.decide(turnOn = true, access = access))
    }

    @Test
    fun case3AppNotificationsTurnedOffIsBlockedOnEveryApiLevel() {
        for (sdk in listOf(26, 32, 33, 36)) {
            val access = NotificationGate.judge(
                sdkInt = sdk,
                permissionGranted = true,
                rationaleVisible = false,
                askedBefore = true,
                appNotificationsEnabled = false,
                channelBlocked = false,
            )
            assertEquals("sdk $sdk", NotificationAccess.BLOCKED, access)
            assertEquals(ToggleAction.REFUSE, BgTogglePolicy.decide(turnOn = true, access = access))
        }
    }

    // ---------------------------------------------------------------- case ①

    @Test
    fun case1ARunStartedWithTheSwitchOffTakesTheCardAway() {
        assertEquals(RunHandoff.REMOVE_CARD, BgRunHandoff.afterRun(userSwitchOn = false))
    }

    @Test
    fun case1ARunStartedWithTheSwitchOnHandsTheCardBackToLearning() {
        assertEquals(RunHandoff.RESUME_LEARNING, BgRunHandoff.afterRun(userSwitchOn = true))
    }

    @Test
    fun case1TheLeaseEndsTheHostItStartedEvenWhenTheRunThrows() {
        var began = 0
        var ended = 0
        val lease = RunCardLease(startHost = { began++; true }, endHost = { ended++ })
        val thrown = runCatching { lease.use<Unit> { throw IllegalStateException("engine refused") } }
        assertTrue(thrown.isFailure)
        assertEquals(1, began)
        assertEquals("a failing run must still hand the card back", 1, ended)
        assertFalse(lease.hosted)
    }

    @Test
    fun case1TheLeaseNeverEndsAHostItDidNotStart() {
        var ended = 0
        val lease = RunCardLease(startHost = { false }, endHost = { ended++ })
        var ran = false
        lease.use { ran = true }
        // A phone that cannot show a card still gets its run: the lease is only
        // the foreground slot, never a gate on the work itself.
        assertTrue(ran)
        assertEquals(0, ended)
        assertFalse(lease.hosted)
    }

    @Test
    fun case1TheLeaseNeverReleasesTwice() {
        var ended = 0
        val lease = RunCardLease(startHost = { true }, endHost = { ended++ })
        lease.use { }
        lease.release()
        assertEquals(1, ended)
    }
}
