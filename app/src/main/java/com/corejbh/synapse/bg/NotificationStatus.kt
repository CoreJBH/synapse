package com.corejbh.synapse.bg

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.corejbh.synapse.core.NotificationAccess
import com.corejbh.synapse.core.NotificationGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The phone's real answer to "can the learning card be seen?", shared by the
 * `Lab` row and `MainActivity`.
 *
 * `Lab` used to read only the persisted switch, so a phone with the notification
 * permission denied showed "on" next to an empty shade and nothing explained it.
 * This object holds the answer in a [StateFlow] that the row collects, and
 * [isCardPosted] reads the system's own list of this app's live notifications, so
 * "learning is on" and "the card is really there" stay two separate, checkable
 * facts.
 */
object NotificationStatus {

    /** The app's existing prefs file; only the key below belongs to this object. */
    const val PREFS = "synapse"
    const val KEY_ASKED = "notif_permission_asked"

    /**
     * Starts at [NotificationAccess.GRANTED] only so the first frame cannot warn
     * about a permission that is fine; `MainActivity.onCreate` refreshes it
     * before the UI is composed.
     */
    private val _access = MutableStateFlow(NotificationAccess.GRANTED)

    /** Live value for Compose; every change goes through [refresh]. */
    val access: StateFlow<NotificationAccess> = _access.asStateFlow()

    /** Re-read the phone and publish it. Called on start, on resume and after the dialog. */
    fun refresh(context: Context, activity: Activity?) {
        _access.value = read(context, activity)
    }

    /** The same decision as [refresh], without publishing it. */
    fun read(context: Context, activity: Activity?): NotificationAccess {
        val permissionGranted = if (Build.VERSION.SDK_INT >= NotificationGate.RUNTIME_PERMISSION_API) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        // Only an Activity can answer this; without one, "no rationale" is the
        // conservative answer, and `askedBefore` decides between ask and blocked.
        val rationaleVisible = activity != null &&
            ActivityCompat.shouldShowRequestPermissionRationale(
                activity, Manifest.permission.POST_NOTIFICATIONS,
            )
        return NotificationGate.judge(
            sdkInt = Build.VERSION.SDK_INT,
            permissionGranted = permissionGranted,
            rationaleVisible = rationaleVisible,
            askedBefore = askedBefore(context),
            appNotificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            channelBlocked = channelBlocked(context),
        )
    }

    /** Record that the dialog goes up now, so a later "no rationale" means denied. */
    fun markAsked(context: Context) {
        prefs(context).edit().putBoolean(KEY_ASKED, true).apply()
    }

    fun askedBefore(context: Context): Boolean = prefs(context).getBoolean(KEY_ASKED, false)

    /**
     * Is the card really in the shade? [NotificationManager.getActiveNotifications]
     * lists only this app's own posts, and a post the permission has suppressed is
     * still reported here — which is exactly what lets the row say "posted but
     * hidden" instead of guessing.
     */
    fun isCardPosted(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return@runCatching false
        nm.activeNotifications.any { it.id == BgLearningService.NOTIFICATION_ID }
    }.getOrDefault(false)

    /** System settings where a blocked app switch or channel can be turned back on. */
    fun openSettings(context: Context) {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK
        val channel = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(flags)
        val app = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(flags)
        if (runCatching { context.startActivity(channel) }.isSuccess) return
        runCatching { context.startActivity(app) }
    }

    private fun channelBlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = nm.getNotificationChannel(BgLearningService.CHANNEL_ID) ?: return false
        return channel.importance == NotificationManager.IMPORTANCE_NONE
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
