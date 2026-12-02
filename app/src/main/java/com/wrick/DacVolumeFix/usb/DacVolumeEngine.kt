package com.wrick.DacVolumeFix.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.wrick.DacVolumeFix.util.AppLogger

data class UnlockResult(
    val success: Boolean,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val appliedVolumeDb: Int,
    val featureUnitId: Int?,
    val message: String,
    /** Plain-text account of what the adapter exposes and what was sent. */
    val report: String = "",
    /** True if the fallback USB reset was used (the adapter re-enumerates). */
    val resetIssued: Boolean = false
)

/**
 * Sets the hardware volume of a USB Audio Class adapter.
 *
 * Works from what the adapter declares in its descriptors rather than assuming
 * the Apple adapter's layout:
 *  - only Feature Units on the playback path (USB stream -> headphones) are
 *    touched, never the microphone path;
 *  - only channels whose volume the adapter marks as settable are written,
 *    whether that is a master channel, left/right channels, or both;
 *  - each control's MIN/MAX range is read and the target is clamped to it.
 *
 * Order of attempts:
 *  1. Interface-addressed SET_CUR without claiming (works when no kernel driver
 *     holds the AudioControl interface).
 *  2. Device-addressed SET_CUR, accepted only if a read-back confirms it.
 *  3. Force-claim the AudioControl interface (this detaches snd-usb-audio),
 *     write, release, then give the interface back to the kernel driver with
 *     USBDEVFS_CONNECT. The adapter is not reset, so the new volume is kept.
 *     Only if that hand-back fails is USBDEVFS_RESET used as a last resort, so
 *     the phone does not stay without audio.
 * Adapters that declare no settable playback volume are left untouched.
 */
object DacVolumeEngine {
    private const val TAG = "DacVolumeEngine"

    private const val REQ_TYPE_SET_INTERFACE = 0x21 // host->device, class, interface
    private const val REQ_TYPE_GET_INTERFACE = 0xA1 // device->host, class, interface
    private const val REQ_TYPE_SET_DEVICE = 0x20 // host->device, class, device
    private const val REQ_TYPE_GET_DEVICE = 0xA0 // device->host, class, device

    // UAC1 request codes
    private const val UAC1_SET_CUR = 0x01
    private const val UAC1_GET_CUR = 0x81
    private const val UAC1_GET_MIN = 0x82
    private const val UAC1_GET_MAX = 0x83

    // UAC2 request codes (direction comes from bmRequestType)
    private const val UAC2_CUR = 0x01
    private const val UAC2_RANGE = 0x02

    private const val FU_VOLUME_CONTROL = 0x02
    private const val APPLE_VENDOR_ID = 0x05AC
    private const val USBDEVFS_RESET = 21780 // _IO('U', 20)

    private const val TIMEOUT_MS = 500

    /** One volume write: a channel of a Feature Unit and the dB wanted there. */
    private data class VolumeWrite(val unit: ParsedFeatureUnit, val channel: Int, val db: Int)

    /** What was actually written, for the report. */
    private data class WriteOutcome(
        val write: VolumeWrite,
        val rangeRaw: Pair<Int, Int>?,
        val sentRaw: Int,
        val readBackRaw: Int?,
        val ok: Boolean
    )

    /**
     * Converts dB to the UAC 8.8 fixed-point value (1/256 dB steps).
     * 0 dB -> 0x0000, -10 dB -> 0xF600, -80 dB -> 0xB000.
     */
    fun dbToUacRaw(volumeDb: Int): Int = volumeDb.coerceIn(-80, 0) * 256

    fun dbToUacVolumeBytes(volumeDb: Int): ByteArray = rawToBytes(dbToUacRaw(volumeDb))

    fun unlockDac(
        usbManager: UsbManager,
        device: UsbDevice,
        targetVolumeDb: Int = 0
    ): UnlockResult {
        val deviceName = device.productName ?: device.deviceName
        val vid = device.vendorId
        val pid = device.productId
        val report = StringBuilder()
        report.appendLine("Device: $deviceName (VID ${hex4(vid)}, PID ${hex4(pid)})")
        report.appendLine("Target: $targetVolumeDb dB")

        fun result(
            success: Boolean,
            unitId: Int?,
            message: String,
            reset: Boolean = false,
            appliedDb: Int = targetVolumeDb
        ): UnlockResult {
            report.appendLine("Result: $message")
            return UnlockResult(success, deviceName, vid, pid, appliedDb, unitId, message, report.toString().trim(), reset)
        }

        // dB actually applied on the main channel (after clamping to the adapter's range)
        fun applied(outcomes: List<WriteOutcome>): Int =
            outcomes.firstOrNull()?.let { Math.round(it.sentRaw / 256.0).toInt() } ?: targetVolumeDb

        if (!usbManager.hasPermission(device)) {
            return result(false, null, "USB permission not granted. Please approve USB access permission.")
        }

        val opened: UsbDeviceConnection? = try {
            usbManager.openDevice(device)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to open USB device: ${e.message}", e)
            null
        }
        val connection = opened ?: return result(false, null, "Could not open USB connection.")

        try {
            // ---- Work out what this adapter offers -----------------------------
            val units = UsbDescriptorParser.findAudioFeatureUnits(connection.rawDescriptors)
            if (units.isEmpty()) {
                report.appendLine("Feature Units: none found in descriptors")
            }
            for (u in units) {
                val path = when (u.isPlayback) {
                    true -> "playback"
                    false -> "other path (e.g. microphone)"
                    null -> "path unknown"
                }
                report.appendLine(
                    "Feature Unit ${u.unitId} on interface ${u.interfaceNumber} " +
                        "(${if (u.isUac2) "UAC2" else "UAC1"}, $path): " +
                        "settable volume channels ${u.volumeChannels.describeChannels()}" +
                        if (u.readOnlyVolumeChannels.isNotEmpty()) ", read-only ${u.readOnlyVolumeChannels.describeChannels()}" else ""
                )
            }

            var candidates = chooseUnits(units)
            if (candidates.isEmpty() && units.isEmpty() && vid == APPLE_VENDOR_ID) {
                // Descriptors unreadable on an Apple adapter: use its known layout.
                val intf = findAudioControlInterface(device)?.id ?: 0
                candidates = listOf(ParsedFeatureUnit(2, intf, false, listOf(1, 2), emptyList(), true))
                report.appendLine("Using the Apple adapter's known layout (unit 2, channels L/R)")
            }
            if (candidates.isEmpty()) {
                return result(
                    false, null,
                    "This adapter does not let the phone set its headphone volume. Nothing was changed."
                )
            }

            val writes = planWrites(candidates, targetVolumeDb)
            val primaryUnit = writes.first().unit.unitId

            // ---- Attempt 1: interface-addressed, no claim ---------------------
            run {
                val outcomes = performWrites(connection, writes, REQ_TYPE_SET_INTERFACE, REQ_TYPE_GET_INTERFACE)
                report.appendOutcomes("Attempt 1 (direct)", outcomes)
                if (outcomes.isNotEmpty() && outcomes.all { it.ok }) {
                    return applied(outcomes).let { result(true, primaryUnit, "Set to $it dB (direct)", appliedDb = it) }
                }
            }

            // ---- Attempt 2: device-addressed, accepted only if verified -------
            run {
                val outcomes = performWrites(connection, writes, REQ_TYPE_SET_DEVICE, REQ_TYPE_GET_DEVICE, requireReadBack = true)
                report.appendOutcomes("Attempt 2 (device-addressed)", outcomes)
                if (outcomes.isNotEmpty() && outcomes.all { it.ok }) {
                    return applied(outcomes).let { result(true, primaryUnit, "Set to $it dB (device-addressed)", appliedDb = it) }
                }
            }

            // ---- Attempt 3: claim, write, hand the interface back -------------
            val controlIntf = findInterface(device, writes.first().unit.interfaceNumber)
                ?: return result(false, primaryUnit, "AudioControl interface not found. Nothing was changed.")

            var claimed = false
            var outcomes: List<WriteOutcome> = emptyList()
            try {
                claimed = try {
                    connection.claimInterface(controlIntf, true)
                } catch (e: Exception) {
                    AppLogger.w(TAG, "claimInterface(force=true) exception: ${e.message}")
                    false
                }
                report.appendLine("Attempt 3: claimed interface ${controlIntf.id}: $claimed")
                if (claimed) {
                    outcomes = performWrites(connection, writes, REQ_TYPE_SET_INTERFACE, REQ_TYPE_GET_INTERFACE)
                    report.appendOutcomes("Attempt 3 (claimed)", outcomes)
                }
            } finally {
                if (claimed) {
                    try {
                        connection.releaseInterface(controlIntf)
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "releaseInterface error: ${e.message}")
                    }
                }
            }

            // claimInterface(force=true) may have detached the kernel driver even if
            // the claim itself failed, so always hand the interface back.
            val reattach = UsbDevfs.reattachKernelDriver(connection.fileDescriptor, controlIntf.id)
            report.appendLine("Audio driver hand-back (USBDEVFS_CONNECT): ${reattach ?: "helper unavailable"}")

            var resetIssued = false
            if (reattach == null || reattach < 0) {
                // Last resort so the phone doesn't stay without audio. A reset makes
                // the adapter re-enumerate and usually reverts its volume.
                resetIssued = resetUsbDevice(connection.fileDescriptor)
                report.appendLine("Fallback USB reset issued: $resetIssued")
            }

            val wroteAll = outcomes.isNotEmpty() && outcomes.all { it.ok }
            return when {
                wroteAll && !resetIssued ->
                    applied(outcomes).let {
                        result(true, primaryUnit, "Set to $it dB (driver handed back; restart playback if silent)", appliedDb = it)
                    }
                wroteAll && resetIssued ->
                    result(false, primaryUnit, "Volume was written, but the adapter had to be reset, which usually undoes it.", reset = true)
                else ->
                    result(false, primaryUnit, "The adapter did not accept the volume command.", reset = resetIssued)
            }
        } finally {
            try {
                connection.close()
            } catch (e: Exception) {
                AppLogger.w(TAG, "Error closing UsbDeviceConnection: ${e.message}")
            }
        }
    }

    /**
     * Picks which Feature Units to write: settable units on the playback path;
     * if the topology couldn't be traced, any settable unit of unknown path.
     */
    private fun chooseUnits(units: List<ParsedFeatureUnit>): List<ParsedFeatureUnit> {
        val settable = units.filter { it.hasSettableVolume }
        val playback = settable.filter { it.isPlayback == true }
        if (playback.isNotEmpty()) return playback
        return settable.filter { it.isPlayback == null }
    }

    /**
     * Puts the target attenuation in exactly one place so it isn't applied twice:
     * on the first unit's left/right channels if it has them (master set to 0 dB),
     * otherwise on its master channel. Any further units are set to 0 dB.
     */
    private fun planWrites(units: List<ParsedFeatureUnit>, targetDb: Int): List<VolumeWrite> {
        val writes = mutableListOf<VolumeWrite>()
        units.forEachIndexed { index, unit ->
            val db = if (index == 0) targetDb else 0
            val perChannel = unit.volumeChannels.filter { it >= 1 }
            if (perChannel.isNotEmpty()) {
                perChannel.forEach { writes.add(VolumeWrite(unit, it, db)) }
                if (0 in unit.volumeChannels) writes.add(VolumeWrite(unit, 0, 0))
            } else {
                writes.add(VolumeWrite(unit, 0, db))
            }
        }
        return writes
    }

    /**
     * Writes every planned value. Stops at the first write the adapter rejects,
     * since the remaining ones would be rejected the same way.
     */
    private fun performWrites(
        connection: UsbDeviceConnection,
        writes: List<VolumeWrite>,
        setType: Int,
        getType: Int,
        requireReadBack: Boolean = false
    ): List<WriteOutcome> {
        val outcomes = mutableListOf<WriteOutcome>()
        for (w in writes) {
            val range = readRange(connection, w, getType)
            var raw = dbToUacRaw(w.db)
            if (range != null) raw = raw.coerceIn(range.first, range.second)

            val sent = connection.controlTransfer(
                setType,
                if (w.unit.isUac2) UAC2_CUR else UAC1_SET_CUR,
                (FU_VOLUME_CONTROL shl 8) or w.channel,
                (w.unit.unitId shl 8) or (w.unit.interfaceNumber and 0xFF),
                rawToBytes(raw),
                2,
                TIMEOUT_MS
            )
            val readBack = if (sent >= 0) readCurrent(connection, w, getType) else null
            val ok = sent >= 0 && (!requireReadBack || readBack == raw)
            outcomes.add(WriteOutcome(w, range, raw, readBack, ok))
            AppLogger.d(TAG, "write $w raw=$raw sent=$sent readBack=$readBack ok=$ok")
            if (!ok) break
        }
        return outcomes
    }

    /** Reads the control's MIN/MAX in 1/256 dB, or null if the adapter won't say. */
    private fun readRange(connection: UsbDeviceConnection, w: VolumeWrite, getType: Int): Pair<Int, Int>? {
        val value = (FU_VOLUME_CONTROL shl 8) or w.channel
        val index = (w.unit.unitId shl 8) or (w.unit.interfaceNumber and 0xFF)
        val range = if (w.unit.isUac2) {
            // Layout 2 parameter block: wNumSubRanges, then (MIN, MAX, RES) per subrange
            val buf = ByteArray(2 + 6 * 8)
            val n = connection.controlTransfer(getType, UAC2_RANGE, value, index, buf, buf.size, TIMEOUT_MS)
            if (n < 8) return null
            val subRanges = (buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)
            if (subRanges < 1) return null
            val last = minOf(subRanges, (n - 2) / 6) - 1
            if (last < 0) return null
            s16(buf, 2) to s16(buf, 2 + 6 * last + 2)
        } else {
            val minBuf = ByteArray(2)
            val maxBuf = ByteArray(2)
            if (connection.controlTransfer(getType, UAC1_GET_MIN, value, index, minBuf, 2, TIMEOUT_MS) < 2) return null
            if (connection.controlTransfer(getType, UAC1_GET_MAX, value, index, maxBuf, 2, TIMEOUT_MS) < 2) return null
            s16(minBuf, 0) to s16(maxBuf, 0)
        }
        // 0x8000 means "silence" (-infinity), not a usable minimum
        val min = if (range.first == Short.MIN_VALUE.toInt()) Short.MIN_VALUE + 1 else range.first
        return if (min <= range.second) min to range.second else null
    }

    private fun readCurrent(connection: UsbDeviceConnection, w: VolumeWrite, getType: Int): Int? {
        val buf = ByteArray(2)
        val n = connection.controlTransfer(
            getType,
            if (w.unit.isUac2) UAC2_CUR else UAC1_GET_CUR,
            (FU_VOLUME_CONTROL shl 8) or w.channel,
            (w.unit.unitId shl 8) or (w.unit.interfaceNumber and 0xFF),
            buf,
            2,
            TIMEOUT_MS
        )
        return if (n >= 2) s16(buf, 0) else null
    }

    private fun findAudioControlInterface(device: UsbDevice): UsbInterface? =
        (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_AUDIO && it.interfaceSubclass == 0x01
        }

    private fun findInterface(device: UsbDevice, number: Int): UsbInterface? =
        (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull {
            it.id == number && it.alternateSetting == 0
        } ?: findAudioControlInterface(device)

    /**
     * Last resort: USBDEVFS_RESET makes the kernel re-probe the adapter so audio
     * comes back. Uses android.system.Os.ioctlInt through reflection, as before.
     */
    private fun resetUsbDevice(fdInt: Int): Boolean {
        return try {
            val fdObj = java.io.FileDescriptor()
            val descField = java.io.FileDescriptor::class.java.getDeclaredField("descriptor")
            descField.isAccessible = true
            descField.setInt(fdObj, fdInt)
            val osClass = Class.forName("android.system.Os")
            val ioctlMethod = osClass.getMethod(
                "ioctlInt",
                java.io.FileDescriptor::class.java,
                Int::class.javaPrimitiveType
            )
            (ioctlMethod.invoke(null, fdObj, USBDEVFS_RESET) as Int) == 0
        } catch (e: Exception) {
            AppLogger.e(TAG, "USBDEVFS_RESET failed: ${e.message}", e)
            false
        }
    }

    private fun rawToBytes(raw: Int): ByteArray =
        byteArrayOf((raw and 0xFF).toByte(), ((raw shr 8) and 0xFF).toByte())

    private fun s16(buf: ByteArray, at: Int): Int =
        (((buf[at + 1].toInt() and 0xFF) shl 8) or (buf[at].toInt() and 0xFF)).toShort().toInt()

    private fun hex4(v: Int): String = "0x" + v.toString(16).uppercase().padStart(4, '0')

    private fun List<Int>.describeChannels(): String =
        if (isEmpty()) "none" else joinToString { if (it == 0) "master" else "ch$it" }

    private fun StringBuilder.appendOutcomes(label: String, outcomes: List<WriteOutcome>) {
        if (outcomes.isEmpty()) {
            appendLine("$label: nothing written")
            return
        }
        for (o in outcomes) {
            val ch = if (o.write.channel == 0) "master" else "ch${o.write.channel}"
            val range = o.rangeRaw?.let { "%.1f..%.1f dB".format(it.first / 256.0, it.second / 256.0) } ?: "range unknown"
            val back = o.readBackRaw?.let { "%.1f dB".format(it / 256.0) } ?: "no read-back"
            appendLine(
                "$label: unit ${o.write.unit.unitId} $ch -> %.1f dB [%s], read-back %s: %s"
                    .format(o.sentRaw / 256.0, range, back, if (o.ok) "OK" else "rejected")
            )
        }
    }
}
