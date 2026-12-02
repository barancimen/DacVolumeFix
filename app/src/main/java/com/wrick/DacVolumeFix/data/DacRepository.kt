package com.wrick.DacVolumeFix.data

import android.content.Context
import android.content.SharedPreferences

class DacRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "dac_volume_fix_prefs"
        private const val KEY_AUTO_APPLY = "auto_apply_enabled"
        private const val KEY_AUDIO_PERMISSION_PROMPTED = "audio_permission_prompted"
        private const val KEY_VOL_PREFIX = "vol_"
        private const val KEY_UNLOCKED_PREFIX = "unlocked_"
        private const val KEY_RESET_PREFIX = "reset_at_"
        private const val KEY_LAST_REPORT = "last_report"
        private const val KEY_ALLOW_TAKEOVER = "allow_takeover"
        private const val KEY_METHOD_PREFIX = "method_"
    }

    var isAutoApplyEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_APPLY, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_APPLY, value).apply()

    var hasPromptedAudioPermission: Boolean
        get() = prefs.getBoolean(KEY_AUDIO_PERMISSION_PROMPTED, false)
        set(value) = prefs.edit().putBoolean(KEY_AUDIO_PERMISSION_PROMPTED, value).apply()

    fun isDeviceUnlocked(vendorId: Int, productId: Int): Boolean {
        return prefs.getBoolean("${KEY_UNLOCKED_PREFIX}${vendorId}_${productId}", false)
    }

    fun setDeviceUnlocked(vendorId: Int, productId: Int, unlocked: Boolean) {
        prefs.edit().putBoolean("${KEY_UNLOCKED_PREFIX}${vendorId}_${productId}", unlocked).apply()
    }

    fun clearAllUnlockedStates() {
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (key.startsWith(KEY_UNLOCKED_PREFIX)) {
                editor.remove(key)
            }
        }
        editor.apply()
    }

    /**
     * Whether the app may take the adapter over from Android's audio driver as a
     * last resort. Off by default: on some phones audio stays silent afterwards
     * until the adapter is replugged.
     */
    var allowTakeover: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_TAKEOVER, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_TAKEOVER, value).apply()

    /** Plain-text report of the last volume attempt, shown on the About screen. */
    var lastReport: String
        get() = prefs.getString(KEY_LAST_REPORT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_REPORT, value).apply()

    /** When the fallback USB reset was last used on this adapter, to avoid re-run loops. */
    fun getLastResetTime(vendorId: Int, productId: Int): Long =
        prefs.getLong("${KEY_RESET_PREFIX}${vendorId}_${productId}", 0L)

    fun setLastResetTime(vendorId: Int, productId: Int, timeMs: Long) {
        prefs.edit().putLong("${KEY_RESET_PREFIX}${vendorId}_${productId}", timeMs).apply()
    }

    /** Addressing that last worked for this adapter (see UnlockResult.method). */
    fun getWorkingMethod(vendorId: Int, productId: Int): String? =
        prefs.getString("${KEY_METHOD_PREFIX}${vendorId}_${productId}", null)

    fun setWorkingMethod(vendorId: Int, productId: Int, method: String?) {
        prefs.edit().putString("${KEY_METHOD_PREFIX}${vendorId}_${productId}", method).apply()
    }

    fun getTargetVolume(vendorId: Int, productId: Int): Int {
        return prefs.getInt(volumeKey(vendorId, productId), 0).coerceIn(-80, 0)
    }

    fun setTargetVolume(vendorId: Int, productId: Int, volumeDb: Int) {
        prefs.edit().putInt(volumeKey(vendorId, productId), volumeDb.coerceIn(-80, 0)).apply()
    }

    private fun volumeKey(vendorId: Int, productId: Int): String {
        return "${KEY_VOL_PREFIX}${vendorId}_${productId}"
    }
}
