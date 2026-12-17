package com.corejbh.synapse

import android.app.Application
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.DeviceIds
import com.corejbh.synapse.core.FileStateStore
import com.corejbh.synapse.core.PrefsKV
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.core.SynapseTeacherCore
import com.corejbh.synapse.core.TeacherBridge
import com.corejbh.synapse.core.ThermalSample
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

/**
 * Process-wide singletons, so the activity and the background learning service
 * share ONE native engine and ONE worker. Two engines would mean two states and
 * a race the mutex could not fix.
 */
class SynapseApplication : Application() {

    lateinit var core: SynapseCore
        private set
    lateinit var chat: ChatStore
        private set
    lateinit var worker: CoreWorker
        private set

    /**
     * Stage B: the teacher bridge. It shares the one native engine through the
     * worker, and its own store lives in the same `synapse` prefs, so the switch,
     * facts and counters survive a restart.
     */
    lateinit var teacher: TeacherBridge
        private set

    /** Stable per-install id the sync preview compares ('this phone' vs 'the file'). */
    private lateinit var deviceIds: DeviceIds
    val deviceId: String get() = deviceIds.deviceId()

    /**
     * The one-touch Auto Run. It lives on the application, not on a composition:
     * the run is hosted by the foreground service and must survive the activity
     * being swiped away.
     */
    lateinit var autoRun: AutoRunHost
        private set

    override fun onCreate() {
        super.onCreate()
        core = SynapseCore(FileStateStore(this))
        chat = ChatStore(PrefsKV(this))
        worker = CoreWorker(core)
        deviceIds = DeviceIds(PrefsKV(this))
        teacher = TeacherBridge.forDevice(PrefsKV(this), SynapseTeacherCore(core))
        autoRun = AutoRunHost(this)
    }

    companion object {
        fun of(context: Context): SynapseApplication =
            context.applicationContext as SynapseApplication

        /**
         * Thermal + battery sample, API guarded: < 29 returns thermal status -1.
         *
         * Stage A also reports whether the phone is charging and whether the
         * screen is on, because the burst duty cycle is only allowed while the
         * phone is calm (charging or dark) — see ThermalGuard.burstAllowed.
         */
        fun sampleThermal(context: Context): ThermalSample {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                pm?.currentThermalStatus ?: -1
            } else {
                -1
            }
            // isInteractive needs no permission; an unknown value counts as "on"
            // so a missing reading can never unlock a burst.
            val screenOn = pm?.isInteractive ?: true
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?: Int.MIN_VALUE
            val temp = if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val battStatus = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = plugged != 0 ||
                battStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
                battStatus == BatteryManager.BATTERY_STATUS_FULL
            return ThermalSample(
                thermalStatus = status,
                batteryTempC = temp,
                batteryLevelPct = pct,
                charging = charging,
                screenOn = screenOn,
            )
        }
    }
}
