package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The permission half of the same story: which of the three phone states
 * `Lab` is looking at. Every case here was a real "the toggle says on but the
 * shade is empty" report waiting to happen.
 */
class NotificationGateTest {

    private fun judge(
        sdkInt: Int = 33,
        permissionGranted: Boolean = false,
        rationaleVisible: Boolean = false,
        askedBefore: Boolean = false,
        appNotificationsEnabled: Boolean = true,
        channelBlocked: Boolean = false,
    ) = NotificationGate.judge(
        sdkInt, permissionGranted, rationaleVisible, askedBefore, appNotificationsEnabled, channelBlocked,
    )

    @Test
    fun belowApi33ThereIsNoRuntimePermission() {
        assertEquals(NotificationAccess.GRANTED, judge(sdkInt = 32))
        assertEquals(NotificationAccess.GRANTED, judge(sdkInt = 26))
    }

    @Test
    fun theBoundaryIsApi33() {
        assertEquals(NotificationAccess.GRANTED, judge(sdkInt = 32))
        assertEquals(NotificationAccess.ASK, judge(sdkInt = 33))
    }

    @Test
    fun aFreshInstallCanBeAsked() {
        // shouldShowRequestPermissionRationale is false before the first ask too,
        // so "never asked" is what keeps this an ASK rather than a BLOCKED.
        assertEquals(
            NotificationAccess.ASK,
            judge(permissionGranted = false, rationaleVisible = false, askedBefore = false),
        )
    }

    @Test
    fun aFirstDenialCanBeAskedAgain() {
        assertEquals(
            NotificationAccess.ASK,
            judge(permissionGranted = false, rationaleVisible = true, askedBefore = true),
        )
    }

    @Test
    fun aSecondDenialIsOnlyFixableInSettings() {
        assertEquals(
            NotificationAccess.BLOCKED,
            judge(permissionGranted = false, rationaleVisible = false, askedBefore = true),
        )
    }

    @Test
    fun aGrantedPermissionShowsTheCard() {
        assertEquals(
            NotificationAccess.GRANTED,
            judge(sdkInt = 36, permissionGranted = true, askedBefore = true),
        )
    }

    @Test
    fun theAppSwitchAndTheChannelOutrankThePermission() {
        // An app-wide "off" is not a permission state: no dialog can undo it.
        assertEquals(
            NotificationAccess.BLOCKED,
            judge(permissionGranted = true, appNotificationsEnabled = false, askedBefore = true),
        )
        assertEquals(
            NotificationAccess.BLOCKED,
            judge(permissionGranted = true, channelBlocked = true, askedBefore = true),
        )
        // ...and it is still the answer while the permission is merely askable,
        // so the row points at settings instead of promising a dialog.
        assertEquals(
            NotificationAccess.BLOCKED,
            judge(permissionGranted = false, channelBlocked = true, askedBefore = false),
        )
    }
}
