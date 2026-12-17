package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kaya's re-QA on `d5f0a75`, as JVM rules — the two holes she found in the
 * notification work, each as the branch the phone actually runs:
 *
 *  **Hole 1** — an Auto Run start threw the permission answer away:
 *  `onRequestNotifications { autoRun.start() }` started the foreground service
 *  whatever the user said, and the panel then read "앱을 밀어도 이어진다" over a
 *  shade the system had been told to keep empty. `AutoRunGate.hostMode` now allows
 *  the host only for a real grant **and** a card-capable app/channel.
 *
 *  **Hole 2** — a background-learning OFF/PAUSE during a run killed the run's own
 *  card: `stopForUser` hid the card, called `stopSelf()` and wrote `core.save()`
 *  between the run's `withCore` calls. `LearningCommandPlan` now writes only the
 *  switch and leaves the card, the service and the checkpoint to
 *  `ACTION_RUN_END`.
 */
class AutoRunHostGateTest {

    // ------------------------------------------------------------------ hole 1

    @Test
    fun hole1AGrantedPermissionOnACardCapablePhoneHostsTheRun() {
        val access = NotificationGate.judge(
            sdkInt = 33,
            permissionGranted = true,
            rationaleVisible = false,
            askedBefore = true,
            appNotificationsEnabled = true,
            channelBlocked = false,
        )
        assertEquals(NotificationAccess.GRANTED, access)
        val mode = AutoRunGate.hostMode(granted = true, access = access)
        assertEquals(AutoRunHostMode.HOST, mode)
        assertTrue("a granted card is what the lease is for", AutoRunGate.mayAcquireHost(mode))
    }

    @Test
    fun hole1ADeniedDialogNeverStartsTheForegroundService() {
        // Fresh install, dialog up, "Don't allow": asked, no rationale, not granted.
        val access = NotificationGate.judge(
            sdkInt = 33,
            permissionGranted = false,
            rationaleVisible = false,
            askedBefore = true,
            appNotificationsEnabled = true,
            channelBlocked = false,
        )
        assertEquals(NotificationAccess.BLOCKED, access)
        val mode = AutoRunGate.hostMode(granted = false, access = access)
        assertEquals(AutoRunHostMode.UNHOSTED_NO_CARD, mode)
        assertFalse(
            "a card posted while notifications are denied stays suppressed",
            AutoRunGate.mayAcquireHost(mode),
        )
    }

    @Test
    fun hole1ADialogSwipedAwayIsUnhostedToo() {
        // No grant, no rationale, never asked before: the gate still says ASK, but
        // this tap's answer was "no", and the answer is what decides.
        val access = NotificationGate.judge(
            sdkInt = 33,
            permissionGranted = false,
            rationaleVisible = false,
            askedBefore = false,
            appNotificationsEnabled = true,
            channelBlocked = false,
        )
        assertEquals(NotificationAccess.ASK, access)
        assertEquals(
            AutoRunHostMode.UNHOSTED_NO_CARD,
            AutoRunGate.hostMode(granted = false, access = access),
        )
    }

    @Test
    fun hole1TheAppSwitchOffIsUnhostedEvenWithThePermission() {
        val access = NotificationGate.judge(
            sdkInt = 36,
            permissionGranted = true,
            rationaleVisible = false,
            askedBefore = true,
            appNotificationsEnabled = false,
            channelBlocked = false,
        )
        assertEquals(NotificationAccess.BLOCKED, access)
        assertEquals(
            AutoRunHostMode.UNHOSTED_NO_CARD,
            AutoRunGate.hostMode(granted = true, access = access),
        )
    }

    @Test
    fun hole1TheChannelAtImportanceNoneIsUnhostedEvenWithThePermission() {
        val access = NotificationGate.judge(
            sdkInt = 34,
            permissionGranted = true,
            rationaleVisible = false,
            askedBefore = true,
            appNotificationsEnabled = true,
            channelBlocked = true,
        )
        assertEquals(NotificationAccess.BLOCKED, access)
        assertEquals(
            AutoRunHostMode.UNHOSTED_NO_CARD,
            AutoRunGate.hostMode(granted = true, access = access),
        )
    }

    @Test
    fun hole1OnlyAGrantAndAGrantedGateMayHost() {
        // The whole table, so no future permission state can quietly start a
        // foreground service that has no card to show.
        for (granted in listOf(true, false)) {
            for (access in NotificationAccess.values()) {
                val mode = AutoRunGate.hostMode(granted, access)
                val hosts = AutoRunGate.mayAcquireHost(mode)
                if (hosts) {
                    assertTrue("only a grant may host: granted=$granted access=$access", granted)
                    assertEquals("only a granted card may host: $access", NotificationAccess.GRANTED, access)
                    assertEquals(AutoRunHostMode.HOST, mode)
                } else {
                    assertEquals(AutoRunHostMode.UNHOSTED_NO_CARD, mode)
                }
            }
        }
        // A granted phone below API 33 (no runtime permission) is the normal path.
        assertEquals(
            AutoRunHostMode.HOST,
            AutoRunGate.hostMode(granted = true, access = NotificationAccess.GRANTED),
        )
    }

    // ------------------------------------------------------------------ hole 2

    /** The switch is on and background learning is hosted when the run starts. */
    private fun learningOn(): BgLearningController =
        BgLearningController(switchOn = false).apply { apply(BgCommand.START) }

    private fun planDuringRun(controller: BgLearningController, command: BgCommand): LearningPlan {
        val step = controller.apply(command)
        return LearningCommandPlan.of(step, controller.userEnabled, hostedRun = true)
    }

    @Test
    fun hole2TheLabToggleOffDuringARunOnlyWritesTheSwitch() {
        val controller = learningOn()
        val plan = planDuringRun(controller, BgCommand.STOP)
        assertTrue("the OFF is recorded in this step", plan.deferToRunEnd)
        assertFalse("the run's card must survive", plan.stopNow)
        assertFalse("no checkpoint between the run's withCore calls", plan.checkpointNow)
        assertFalse("no loop under the run", plan.startLoopNow)
        assertFalse("the switch is the one thing written", plan.switchOn)
        assertFalse("the controller's switch is off", controller.userEnabled)
    }

    @Test
    fun hole2TheCardPauseButtonDuringARunWaitsForTheSameEnd() {
        val viaCard = planDuringRun(learningOn(), BgCommand.PAUSE)
        val viaToggle = planDuringRun(learningOn(), BgCommand.STOP)
        assertEquals(
            "the shade button and the Lab switch are one switch",
            viaCard,
            viaToggle,
        )
        assertEquals("pause", viaCard.logEvent)
    }

    @Test
    fun hole2TheCleanupAndTheCheckpointLandAtTheRunEnd() {
        val controller = learningOn()
        val during = planDuringRun(controller, BgCommand.STOP)
        assertTrue(during.deferToRunEnd)

        // ACTION_RUN_END: the persisted switch is off, so the card goes and the
        // checkpoint the OFF owed is written here — once, after the run.
        val handoff = BgRunHandoff.afterRun(userSwitchOn = false)
        assertEquals(RunHandoff.REMOVE_CARD, handoff)
        val end = LearningCommandPlan.atRunEnd(handoff, deferredPause = true)
        assertTrue("the card and the service go now", end.stopNow)
        assertTrue("the deferred checkpoint is written now", end.checkpointNow)
        assertFalse(end.deferToRunEnd)
        assertFalse(end.startLoopNow)
        assertFalse(end.switchOn)
        assertEquals("the pause line an OFF would have written", "pause", end.logEvent)
    }

    @Test
    fun hole2AnOffThenOnDuringARunHandsTheCardBackInstead() {
        val controller = learningOn()
        planDuringRun(controller, BgCommand.STOP)
        val after = planDuringRun(controller, BgCommand.START)
        assertFalse("an ON never stops anything", after.stopNow)
        assertFalse("and never starts the loop under the run", after.startLoopNow)
        assertTrue(after.switchOn)
        assertFalse(after.deferToRunEnd)

        val end = LearningCommandPlan.atRunEnd(BgRunHandoff.afterRun(userSwitchOn = true), deferredPause = true)
        assertTrue("learning resumes when the run's card is handed back", end.startLoopNow)
        assertFalse("nothing is torn down", end.stopNow)
        assertFalse(end.checkpointNow)
        assertEquals("", end.logEvent)
    }

    @Test
    fun hole2AStartDuringARunStillNeverStartsTheLoop() {
        val plan = planDuringRun(learningOn(), BgCommand.START)
        assertFalse("a loop stepping between the run's calls would pollute its numbers", plan.startLoopNow)
        assertFalse(plan.stopNow)
        assertFalse(plan.checkpointNow)
        assertFalse(plan.deferToRunEnd)
        assertTrue(plan.switchOn)
    }

    @Test
    fun hole2ARunEndedWithTheSwitchAlreadyOffInventsNoPause() {
        // A run started with the switch off: the card comes away, but there was no
        // user pause to log — `stopForUser` keeps the same rule for a STOP that
        // arrives at a service that never ran.
        val end = LearningCommandPlan.atRunEnd(RunHandoff.REMOVE_CARD, deferredPause = false)
        assertTrue(end.stopNow)
        assertTrue(end.checkpointNow)
        assertEquals("", end.logEvent)
    }

    @Test
    fun hole2OutsideARunAnOffIsStillImmediate() {
        // The path that was already correct must not regress: no run, so the card
        // goes, the checkpoint is written and the service stops in that step.
        val controller = learningOn()
        val step = controller.apply(BgCommand.STOP)
        val plan = LearningCommandPlan.of(step, controller.userEnabled, hostedRun = false)
        assertFalse(plan.deferToRunEnd)
        assertTrue(plan.stopNow)
        assertTrue(plan.checkpointNow)
        assertFalse(plan.startLoopNow)
        assertFalse(plan.switchOn)
        assertEquals("pause", plan.logEvent)
    }

    @Test
    fun hole2NoPlanEverSweepsOrSavesWhileDeferring() {
        // Every command × hosted/not, walked: a deferred step may write the switch
        // and nothing else, and a step outside a run is what does the tidying up.
        for (startOn in listOf(true, false)) {
            for (hostedRun in listOf(true, false)) {
                for (command in BgCommand.values()) {
                    val controller = BgLearningController(switchOn = startOn)
                    val step = controller.apply(command)
                    val plan = LearningCommandPlan.of(step, controller.userEnabled, hostedRun)
                    val where = "startOn=$startOn hostedRun=$hostedRun command=$command"
                    assertFalse(where, plan.deferToRunEnd && plan.stopNow)
                    assertFalse(where, plan.deferToRunEnd && plan.checkpointNow)
                    assertFalse(where, plan.deferToRunEnd && plan.startLoopNow)
                    assertFalse(where, plan.stopNow && plan.startLoopNow)
                    if (plan.deferToRunEnd) {
                        assertFalse("a deferred step only ever turns the switch off: $where", plan.switchOn)
                    }
                }
            }
        }
    }
}
