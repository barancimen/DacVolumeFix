package com.wrick.DacVolumeFix.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.wrick.DacVolumeFix.R
import com.wrick.DacVolumeFix.data.DacRepository
import com.wrick.DacVolumeFix.usb.DacVolumeEngine
import com.wrick.DacVolumeFix.usb.PlugStability
import com.wrick.DacVolumeFix.usb.UnlockResult
import com.wrick.DacVolumeFix.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import android.media.AudioDeviceInfo
import android.media.AudioManager

class UsbUnlockService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activeRuns = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var latestStartId = 0
    private lateinit var repository: DacRepository
    private lateinit var notificationManager: NotificationManager

    companion object {
        private const val TAG = "UsbUnlockService"
        const val CHANNEL_ID = "dac_volume_unlock_channel"
        const val ONGOING_NOTIFICATION_ID = 1001
        private const val EXTRA_FOREGROUND = "extra_foreground"
        const val COMPLETED_NOTIFICATION_ID = 1002

        const val ACTION_UNLOCK = "com.wrick.DacVolumeFix.ACTION_UNLOCK"
        const val ACTION_UNLOCK_COMPLETED = "com.wrick.DacVolumeFix.ACTION_UNLOCK_COMPLETED"
        const val EXTRA_TARGET_DB = "extra_target_db"
        private const val RESET_GUARD_MS = 15_000L

        // After a plug-in, the adapter must stay connected as the same USB device,
        // and Android must list it as an audio output, for this long before the
        // app sends anything. Some phones cut the adapter's power right after
        // plug-in (a USB-C power "hard reset") and it reconnects as a new device;
        // the clock restarts every time that happens.
        private const val PLUG_STABLE_MS = 5_000L
        private const val PLUG_WAIT_MAX_MS = 25_000L

        // For a manual Apply: how long to wait for Android's audio output.
        private const val MANUAL_AUDIO_WAIT_MS = 3_000L

        // Only one volume attempt may talk to an adapter at a time.
        private val unlockMutex = Mutex()

        // Only one plug-in run at a time: it always targets the adapter as it is
        // at the moment of sending, so further plug-in events while it waits
        // (e.g. the adapter reconnecting) need no run of their own.
        private val autoRunActive = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * Starts the service.
         *
         * Android 14+: as a foreground service of type "shortService". It must be
         * a foreground service, or Samsung's background freezer (Freecess) can
         * freeze the app during its post-plug-in wait, so the volume is never sent
         * (seen on a Galaxy A56: "FreecessController: FZ ... reason: Bg").
         * It must NOT be of type "connectedDevice": that type makes ActivityManager
         * check USB permission by calling UsbManager.getDeviceList() while holding
         * its global lock, which right after plug-in deadlocks with Android's USB
         * and audio services until the watchdog restarts the system. The
         * "shortService" type has no permission check, and the job (well under a
         * minute) fits its 3-minute limit.
         *
         * Older Android versions: an ordinary service, as before.
         *
         * Callers are a visible activity (the plug-in trampoline, MainActivity)
         * or the app's own UI, so the app is in the foreground when it starts.
         */
        fun startForDevice(context: Context, device: UsbDevice?, targetDb: Int? = null): Boolean {
            val intent = Intent(context, UsbUnlockService::class.java).apply {
                action = ACTION_UNLOCK
                device?.let { putExtra(UsbManager.EXTRA_DEVICE, it) }
                targetDb?.let { putExtra(EXTRA_TARGET_DB, it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    context.startForegroundService(intent.putExtra(EXTRA_FOREGROUND, true))
                    return true
                } catch (e: IllegalStateException) {
                    // Includes ForegroundServiceStartNotAllowedException; fall back below.
                    AppLogger.w(TAG, "Foreground start refused, trying an ordinary start: ${e.message}")
                    intent.removeExtra(EXTRA_FOREGROUND)
                }
            }
            return try {
                context.startService(intent)
                true
            } catch (e: IllegalStateException) {
                // Android refuses to start services for apps in the background.
                val msg = "Android didn't let the app run in the background just now, so nothing was sent. Tap Apply once audio plays."
                AppLogger.w(TAG, "$msg (${e.message})")
                DacRepository(context).lastReport = msg
                false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = DacRepository(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        AppLogger.i(TAG, "UsbUnlockService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLogger.i(TAG, "UsbUnlockService onStartCommand received")

        // Every startForegroundService() must be answered with startForeground(),
        // promptly, even for a start that turns out to be a duplicate.
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) {
            try {
                startForeground(
                    ONGOING_NOTIFICATION_ID,
                    buildOngoingNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                )
            } catch (e: Exception) {
                // Carry on as an ordinary service rather than not at all.
                AppLogger.w(TAG, "startForeground(shortService) failed: ${e.message}")
            }
        }

        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        } ?: findConnectedAudioDevice(usbManager)

        val automatic = intent?.hasExtra(EXTRA_TARGET_DB) != true
        val ownsAutoRun = automatic && autoRunActive.compareAndSet(false, true)
        latestStartId = startId
        activeRuns.incrementAndGet()

        // Maximum lifetime (includes waiting for the adapter to settle):
        // try/finally always stops the service once no run is left
        serviceScope.launch {
            try {
                if (automatic && !ownsAutoRun) {
                    AppLogger.i(TAG, "Plug-in run already waiting; it will use the reconnected adapter.")
                } else {
                    withTimeout(PLUG_WAIT_MAX_MS + 15_000L) {
                        unlockMutex.withLock {
                            handleUnlock(usbManager, device, intent, automatic)
                        }
                    }
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Unlock operation timed out or failed: ${e.message}", e)
            } finally {
                if (ownsAutoRun) autoRunActive.set(false)
                // Stop only when no other run is still going: stopping the service
                // would cancel a plug-in run that is still waiting for the adapter.
                if (activeRuns.decrementAndGet() == 0) {
                    AppLogger.i(TAG, "All runs finished: stopForeground + stopSelf")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    // Only stops if no newer start arrived in the meantime.
                    stopSelf(latestStartId)
                }
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun handleUnlock(
        usbManager: UsbManager,
        requestedDevice: UsbDevice?,
        intent: Intent?,
        automatic: Boolean
    ) {
        if (requestedDevice == null) {
            AppLogger.w(TAG, "No target USB audio device available for unlock.")
            return
        }
        val vid = requestedDevice.vendorId
        val pid = requestedDevice.productId

        val now = System.currentTimeMillis()

        // Loop guard: if the last attempt had to reset the adapter, the reset itself
        // re-plugs it and fires USB_DEVICE_ATTACHED again. Don't run again right away.
        val sinceReset = now - repository.getLastResetTime(vid, pid)
        if (automatic && sinceReset in 0 until RESET_GUARD_MS) {
            AppLogger.i(TAG, "Skipping auto-apply: adapter was reset ${sinceReset}ms ago")
            return
        }

        val specifiedDb = intent?.getIntExtra(EXTRA_TARGET_DB, Integer.MIN_VALUE)
        val targetVolumeDb = if (specifiedDb != null && specifiedDb != Integer.MIN_VALUE) {
            specifiedDb
        } else {
            repository.getTargetVolume(vid, pid)
        }

        // Never use the UsbDevice from the plug-in event directly: if the adapter
        // reconnected since, that object refers to a device that no longer exists.
        // Look it up fresh, and on plug-in wait until it has been stable for a while.
        val device: UsbDevice = if (automatic) {
            waitForStableAdapter(usbManager, vid, pid) ?: run {
                val msg = "The adapter didn't stay connected long enough after plug-in, so nothing was sent. Tap Apply once audio plays."
                AppLogger.w(TAG, msg)
                repository.lastReport = msg
                return
            }
        } else {
            val current = findAdapter(usbManager, vid, pid)
            if (current == null || !waitForUsbAudioOutput(MANUAL_AUDIO_WAIT_MS)) {
                val msg = "The adapter isn't connected as an audio output right now, so nothing was sent."
                AppLogger.w(TAG, msg)
                repository.lastReport = msg
                return
            }
            current
        }

        // Last check right before sending: still the same connection?
        if (findAdapter(usbManager, vid, pid)?.deviceName != device.deviceName) {
            val msg = "The adapter reconnected just before sending, so nothing was sent."
            AppLogger.w(TAG, msg)
            repository.lastReport = msg
            return
        }

        // Run USB unlock sequence with a strict 6000ms timeout (on the fresh device)
        val result = try {
            withTimeout(6000L) {
                DacVolumeEngine.unlockDac(
                    usbManager, device, targetVolumeDb, repository.allowTakeover,
                    preferredMethod = repository.getWorkingMethod(vid, pid)
                )
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Unlock operation timed out or failed: ${e.message}", e)
            UnlockResult(
                success = false,
                deviceName = device.productName ?: "USB Audio Device",
                vendorId = device.vendorId,
                productId = device.productId,
                appliedVolumeDb = targetVolumeDb,
                featureUnitId = null,
                message = "Timed out after 6000ms: ${e.message}"
            )
        }

        repository.lastReport = result.report.ifBlank { result.message }
        if (result.resetIssued) {
            repository.setLastResetTime(device.vendorId, device.productId, System.currentTimeMillis())
        }

        if (result.success && result.method != null) {
            repository.setWorkingMethod(device.vendorId, device.productId, result.method)
        }

        if (result.success) {
            repository.setDeviceUnlocked(device.vendorId, device.productId, true)
            val completedIntent = Intent(ACTION_UNLOCK_COMPLETED).apply {
                setPackage(packageName)
                putExtra(UsbManager.EXTRA_DEVICE, device)
                putExtra(EXTRA_TARGET_DB, targetVolumeDb)
            }
            sendBroadcast(completedIntent)
        } else {
            repository.setDeviceUnlocked(device.vendorId, device.productId, false)
        }

        // Update the SAME notification in place (ID 1001)
        val title = if (result.success) {
            if (result.appliedVolumeDb == 0) "Volume Unlocked — 0 dB Full Output" else "Volume Unlocked — ${result.appliedVolumeDb} dB"
        } else {
            "DAC Volume Unlock Failed"
        }

        val text = if (result.success) {
            result.deviceName
        } else {
            "${result.deviceName}: ${result.message}"
        }

        // Post the updated notification: stays in shade until swiped or tapped by user
        val contentIntent = android.app.PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.wrick.DacVolumeFix.ui.MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                android.app.PendingIntent.FLAG_UPDATE_CURRENT
            }
        )

        val finalNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification_dac)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOngoing(false)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(COMPLETED_NOTIFICATION_ID, finalNotification)
        AppLogger.i(TAG, "Unlock outcome: ${result.message}")
    }

    /** The currently connected USB device with this VID/PID that has an audio interface. */
    private fun findAdapter(usbManager: UsbManager, vid: Int, pid: Int): UsbDevice? =
        usbManager.deviceList.values.firstOrNull { d ->
            d.vendorId == vid && d.productId == pid &&
                (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
        }

    private fun hasUsbAudioOutput(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }

    /**
     * Waits until the adapter has stayed connected as the same USB device
     * (same /dev/bus/usb path, which changes on every reconnect) and Android has
     * listed a USB audio output, both continuously for PLUG_STABLE_MS.
     * Returns that device, or null if that doesn't happen within PLUG_WAIT_MAX_MS.
     */
    private suspend fun waitForStableAdapter(usbManager: UsbManager, vid: Int, pid: Int): UsbDevice? {
        val id = PlugStability.waitForStable(
            stableMs = PLUG_STABLE_MS,
            maxMs = PLUG_WAIT_MAX_MS,
            pollMs = 250L,
            now = { System.currentTimeMillis() },
            sleep = { delay(it) },
            currentConnection = { findAdapter(usbManager, vid, pid)?.deviceName },
            isReady = { hasUsbAudioOutput() }
        ) ?: return null
        return findAdapter(usbManager, vid, pid)?.takeIf { it.deviceName == id }
    }

    /** True once Android lists a USB audio output, i.e. the adapter is set up. */
    private suspend fun waitForUsbAudioOutput(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (hasUsbAudioOutput()) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(250L)
        }
    }

    private fun findConnectedAudioDevice(usbManager: UsbManager): UsbDevice? {
        val devices = usbManager.deviceList.values
        for (device in devices) {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                    return device
                }
            }
        }
        // Never fall back to a non-audio USB device.
        return null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DAC Volume Status",
                NotificationManager.IMPORTANCE_LOW // Low importance so it doesn't beep or buzz during music playback
            ).apply {
                description = "Shows confirmation when USB DAC volume register is unlocked"
                setSound(null, null)
                enableVibration(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildOngoingNotification() =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Setting DAC volume…")
            .setSmallIcon(R.drawable.ic_notification_dac)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    /**
     * Android 14+: a shortService that runs past its 3-minute limit must stop,
     * or Android reports it as not responding. Our job takes well under a
     * minute, so this is only a safety net.
     */
    override fun onTimeout(startId: Int) {
        AppLogger.w(TAG, "shortService time limit reached; stopping")
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        AppLogger.i(TAG, "UsbUnlockService destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
