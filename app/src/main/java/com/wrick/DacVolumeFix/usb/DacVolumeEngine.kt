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
    val resetIssued: Boolean = false,
    /** Which addressing worked ("interface", "device", "other", "takeover"), to reuse next time. */
    val method: String? = null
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
 *  2. The same SET_CUR addressed to the device, an endpoint or "other". Linux
 *     usbfs passes these through without the interface being claimed, so the
 *     kernel audio driver is never disturbed. Confirmed by read-back when the
 *     adapter supports it; otherwise reported as accepted but unconfirmed.
 *  3. Only if the user allows takeover: force-claim the AudioControl interface
 *     (this detaches snd-usb-audio), write, release, and make sure the kernel
 *     driver is re-attached (USBDEVFS_CONNECT, USB reset as a last resort).
 *     On some phones snd-usb-audio will not recover from this until the
 *     adapter is replugged, so it is off by default.
 * Adapters that declare no settable playback volume are left untouched.
 */
object DacVolumeEngine {
    private const val TAG = "DacVolumeEngine"

    private const val REQ_TYPE_SET_INTERFACE = 0x21 // host->device, class, interface
    private const val REQ_TYPE_GET_INTERFACE = 0xA1 // device->host, class, interface
    private const val REQ_TYPE_SET_DEVICE = 0x20 // host->device, class, device
    private const val REQ_TYPE_GET_DEVICE = 0xA0 // device->host, class, device
    private const val REQ_TYPE_SET_ENDPOINT = 0x22 // host->device, class, endpoint
    private const val REQ_TYPE_GET_ENDPOINT = 0xA2
    private const val REQ_TYPE_SET_OTHER = 0x23 // host->device, class, other
    private const val REQ_TYPE_GET_OTHER = 0xA3

    /** Recipients Linux usbfs passes through without claiming the interface. */
    private val NO_TAKEOVER_RECIPIENTS = listOf(
        // Endpoint-addressed requests stay in: on the Galaxy A56 + Juo JDCFA35
        // they are the only no-takeover form the adapter accepts. (With the
        // AudioControl interface 0 in wIndex's low byte, usbfs treats them as
        // addressed to endpoint 0 and lets them through without a claim.)
        Triple("device", REQ_TYPE_SET_DEVICE, REQ_TYPE_GET_DEVICE),
        Triple("endpoint", REQ_TYPE_SET_ENDPOINT, REQ_TYPE_GET_ENDPOINT),
        Triple("other", REQ_TYPE_SET_OTHER, REQ_TYPE_GET_OTHER)
    )

    private const val EBUSY = 16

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

    private const val TIMEOUT_MS = 500

    /** One volume write: a channel of a Feature Unit and the dB wanted there. */
    private data class VolumeWrite(val unit: ParsedFeatureUnit, val channel: Int, val db: Int)

    /** What was actually written, for the report. */
    private data class WriteOutcome(
        val write: VolumeWrite,
        val rangeRaw: Pair<Int, Int>?,
        val sentRaw: Int,
        val sent: Int,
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
        targetVolumeDb: Int = 0,
        allowTakeover: Boolean = false,
        preferredMethod: String? = null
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
            appliedDb: Int = targetVolumeDb,
            method: String? = null
        ): UnlockResult {
            report.appendLine("Result: $message")
            return UnlockResult(success, deviceName, vid, pid, appliedDb, unitId, message, report.toString().trim(), reset, method)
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

            // ---- Known adapter: use only what worked last time -----------------
            // Keeps the number of requests sent to the adapter to a minimum.
            NO_TAKEOVER_RECIPIENTS.firstOrNull { it.first == preferredMethod }?.let { (label, setType, getType) ->
                val outcomes = performWrites(connection, writes, setType, getType)
                report.appendOutcomes("Remembered method ($label)", outcomes)
                if (outcomes.size == writes.size && outcomes.all { it.sent >= 0 }) {
                    return applied(outcomes).let {
                        result(true, primaryUnit, "Set to $it dB ($label-addressed, remembered)", appliedDb = it, method = label)
                    }
                }
            }

            // ---- Attempt 1: interface-addressed, no claim ---------------------
            run {
                val outcomes = performWrites(connection, writes, REQ_TYPE_SET_INTERFACE, REQ_TYPE_GET_INTERFACE)
                report.appendOutcomes("Attempt 1 (interface, no takeover)", outcomes)
                if (outcomes.isNotEmpty() && outcomes.all { it.ok }) {
                    return applied(outcomes).let { result(true, primaryUnit, "Set to $it dB (direct)", appliedDb = it, method = "interface") }
                }
            }

            // ---- Attempt 2: other recipients, no takeover ----------------------
            // Linux lets these through without the interface being claimed, so the
            // kernel audio driver is never disturbed. Many adapter chips only look
            // at wValue/wIndex and accept them as if they were interface-addressed.
            var unverified: Pair<String, List<WriteOutcome>>? = null
            for ((label, setType, getType) in NO_TAKEOVER_RECIPIENTS) {
                val outcomes = performWrites(connection, writes, setType, getType)
                report.appendOutcomes("Attempt 2 ($label, no takeover)", outcomes)
                val allSent = outcomes.size == writes.size && outcomes.all { it.sent >= 0 }
                val allVerified = allSent && outcomes.all { it.readBackRaw == it.sentRaw }
                if (allVerified) {
                    return applied(outcomes).let {
                        result(true, primaryUnit, "Set to $it dB ($label-addressed, confirmed)", appliedDb = it, method = label)
                    }
                }
                if (allSent && unverified == null) unverified = label to outcomes
            }

            if (!allowTakeover) {
                unverified?.let { (label, outcomes) ->
                    return applied(outcomes).let {
                        result(
                            true, primaryUnit,
                            "Sent $it dB ($label-addressed). The adapter accepted it but can't confirm it: " +
                                "listen for whether the volume dropped.",
                            appliedDb = it,
                            method = label
                        )
                    }
                }
                return result(
                    false, primaryUnit,
                    "The adapter only accepts the command when the app takes it over from Android's audio driver, " +
                        "which can leave audio silent until replug. Takeover is off, so nothing was changed."
                )
            }

            // ---- Attempt 3 (opt-in): claim, write, hand the interface back -----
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
                report.appendLine("Attempt 3 (takeover): claimed interface ${controlIntf.id}: $claimed")
                if (claimed) {
                    outcomes = performWrites(connection, writes, REQ_TYPE_SET_INTERFACE, REQ_TYPE_GET_INTERFACE)
                    report.appendOutcomes("Attempt 3 (takeover)", outcomes)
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

            // Android's releaseInterface usually re-attaches the kernel driver itself;
            // if it didn't (or the claim failed half-way), do it here. -EBUSY means a
            // driver is already bound again, which is fine.
            val reattach = UsbDevfs.reattachKernelDriver(connection.fileDescriptor, controlIntf.id)
            val reattached = reattach != null && (reattach >= 0 || reattach == -EBUSY)
            report.appendLine(
                "Audio driver hand-back: " + when {
                    reattach == null -> "helper unavailable"
                    reattach == -EBUSY -> "already re-attached by Android"
                    reattach >= 0 -> "re-attached"
                    else -> "failed ($reattach)"
                }
            )

            var resetIssued = false
            if (!reattached) {
                // Last resort so the phone doesn't stay without audio. A reset makes
                // the adapter re-enumerate and usually reverts its volume.
                resetIssued = UsbDevfs.resetDevice(connection.fileDescriptor) == 0
                report.appendLine("Fallback USB reset issued: $resetIssued")
            }

            val wroteAll = outcomes.isNotEmpty() && outcomes.all { it.ok }
            return when {
                wroteAll && !resetIssued ->
                    applied(outcomes).let {
                        result(
                            true, primaryUnit,
                            "Set to $it dB via takeover. If audio is silent now, replug the adapter " +
                                "(this resets its volume) and turn takeover off.",
                            appliedDb = it
                        )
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
            outcomes.add(WriteOutcome(w, range, raw, sent, readBack, ok))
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
            val status = when {
                o.sent < 0 -> "rejected"
                o.readBackRaw == o.sentRaw -> "OK, confirmed"
                else -> "accepted"
            }
            appendLine(
                "$label: unit ${o.write.unit.unitId} $ch -> %.1f dB [%s], read-back %s: %s"
                    .format(o.sentRaw / 256.0, range, back, status)
            )
        }
    }
}
