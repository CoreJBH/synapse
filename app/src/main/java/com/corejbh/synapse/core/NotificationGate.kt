package com.corejbh.synapse.core

/**
 * Whether the background-learning card can actually be seen in the shade.
 *
 * The card is a foreground-service notification, and on Android 13+ (API 33)
 * `POST_NOTIFICATIONS` is a runtime permission that a freshly installed app does
 * **not** have. The service keeps running without it — Android only hides the
 * card and shows the app in the Task Manager instead — so "the toggle is on but
 * there is no notification" is a real state the UI has to name instead of
 * assuming the card is there.
 *
 * [NotificationGate.judge] is the one place that decides which of the three
 * states the phone is in, with no Android types in it, so the JVM test can walk
 * every combination the phone can report.
 */
enum class NotificationAccess {
    /** The card appears as soon as the service posts it (4101). */
    GRANTED,

    /** API 33+ and not granted yet — the system will still show the dialog. */
    ASK,

    /** Only the user can change it now, in system settings. */
    BLOCKED,
}

object NotificationGate {

    /** Android 13 (API 33) is where POST_NOTIFICATIONS became a runtime permission. */
    const val RUNTIME_PERMISSION_API = 33

    /**
     * @param sdkInt                   `Build.VERSION.SDK_INT`
     * @param permissionGranted        `checkSelfPermission(POST_NOTIFICATIONS) == GRANTED`
     *                                 (always true below [RUNTIME_PERMISSION_API])
     * @param rationaleVisible         `shouldShowRequestPermissionRationale(...)`
     * @param askedBefore              the app has already put the dialog up once (persisted)
     * @param appNotificationsEnabled  `NotificationManagerCompat.areNotificationsEnabled()`
     * @param channelBlocked           the learning channel's importance is `IMPORTANCE_NONE`
     *
     * Two things are deliberately not permission states:
     *
     *  - The **app switch** and the **channel** can be turned off by the user at
     *    any API level, and no runtime request can turn them back on: those are
     *    [NotificationAccess.BLOCKED] whatever the permission says.
     *  - Before the very first ask, `shouldShowRequestPermissionRationale` is
     *    `false` exactly as it is after a permanent denial, so the persisted
     *    `askedBefore` flag is what tells "never asked" from "denied twice". A
     *    dialog the user swiped away also leaves both flags false-y after the
     *    ask; that case lands on [NotificationAccess.BLOCKED], and the settings
     *    screen the row offers is where the truth is shown.
     */
    fun judge(
        sdkInt: Int,
        permissionGranted: Boolean,
        rationaleVisible: Boolean,
        askedBefore: Boolean,
        appNotificationsEnabled: Boolean,
        channelBlocked: Boolean,
    ): NotificationAccess {
        if (!appNotificationsEnabled || channelBlocked) return NotificationAccess.BLOCKED
        if (sdkInt < RUNTIME_PERMISSION_API || permissionGranted) return NotificationAccess.GRANTED
        return if (rationaleVisible || !askedBefore) NotificationAccess.ASK
        else NotificationAccess.BLOCKED
    }
}
