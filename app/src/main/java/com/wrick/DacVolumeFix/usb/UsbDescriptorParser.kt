package com.wrick.DacVolumeFix.usb

import com.wrick.DacVolumeFix.util.AppLogger

/**
 * A Feature Unit found in the AudioControl interface, with the channels whose
 * volume the host is allowed to set. Channel 0 is the master channel; 1 and up
 * are the individual channels (1 = left, 2 = right on a stereo adapter).
 */
data class ParsedFeatureUnit(
    val unitId: Int,
    val interfaceNumber: Int,
    val isUac2: Boolean,
    val volumeChannels: List<Int>,
    val readOnlyVolumeChannels: List<Int>,
    /**
     * true  = sits between the USB audio stream and the headphone output,
     * false = belongs to another path (e.g. microphone capture),
     * null  = the adapter's topology could not be traced.
     */
    val isPlayback: Boolean? = null
) {
    val hasSettableVolume: Boolean get() = volumeChannels.isNotEmpty()
}

/** One node of the AudioControl graph: a terminal or a unit. */
private data class AudioEntity(
    val id: Int,
    val subtype: Int,
    val sources: List<Int>,
    val terminalType: Int? = null
)

object UsbDescriptorParser {
    private const val TAG = "UsbDescriptorParser"

    private const val DESC_TYPE_INTERFACE = 0x04
    private const val DESC_TYPE_CS_INTERFACE = 0x24

    private const val USB_CLASS_AUDIO = 0x01
    private const val USB_SUBCLASS_AUDIOCONTROL = 0x01

    // bInterfaceProtocol of the AudioControl interface for UAC 2.0
    private const val UAC2_PROTOCOL = 0x20

    private const val UAC_SUBTYPE_INPUT_TERMINAL = 0x02
    private const val UAC_SUBTYPE_OUTPUT_TERMINAL = 0x03
    private const val UAC_SUBTYPE_MIXER_UNIT = 0x04
    private const val UAC_SUBTYPE_SELECTOR_UNIT = 0x05
    private const val UAC_SUBTYPE_FEATURE_UNIT = 0x06
    private const val UAC_SUBTYPE_07 = 0x07 // UAC1 Processing Unit / UAC2 Effect Unit
    private const val UAC_SUBTYPE_08 = 0x08 // UAC1 Extension Unit / UAC2 Processing Unit
    private const val UAC2_SUBTYPE_EXTENSION_UNIT = 0x09
    private const val UAC2_SUBTYPE_SAMPLE_RATE_CONVERTER = 0x0D

    // Terminal type of the USB audio stream itself (host <-> adapter data)
    private const val TERMINAL_USB_STREAMING = 0x0101

    /**
     * Parses the raw USB configuration descriptors and returns every Feature Unit
     * in an AudioControl interface, with the channels whose volume can be set.
     *
     * UAC1 Feature Unit layout:
     *   bLength, bDescriptorType, bDescriptorSubtype, bUnitID, bSourceID,
     *   bControlSize, bmaControls[0..n] (bControlSize bytes each), iFeature
     *   -> entries (master + n channels) = (bLength - 7) / bControlSize
     *   Volume is bit D1 of each bmaControls entry.
     *
     * UAC2 Feature Unit layout:
     *   bLength, bDescriptorType, bDescriptorSubtype, bUnitID, bSourceID,
     *   bmaControls[0..n] (4 bytes each), iFeature
     *   -> entries (master + n channels) = (bLength - 6) / 4
     *   Volume is bits D3..D2 of each bmaControls entry: 0b11 = host-settable,
     *   0b01 = read-only.
     */
    fun findAudioFeatureUnits(rawDescriptors: ByteArray?): List<ParsedFeatureUnit> {
        val results = mutableListOf<ParsedFeatureUnit>()
        if (rawDescriptors == null || rawDescriptors.isEmpty()) {
            AppLogger.w(TAG, "rawDescriptors is null or empty")
            return results
        }

        val entities = mutableMapOf<Int, AudioEntity>()
        var offset = 0
        var currentInterfaceNumber = 0
        var isAudioControlInterface = false
        var isUac2 = false

        while (offset < rawDescriptors.size) {
            val length = u8(rawDescriptors, offset)
            if (length < 2 || offset + length > rawDescriptors.size) break

            val descType = u8(rawDescriptors, offset + 1)

            if (descType == DESC_TYPE_INTERFACE && length >= 9) {
                currentInterfaceNumber = u8(rawDescriptors, offset + 2)
                val intfClass = u8(rawDescriptors, offset + 5)
                val intfSubClass = u8(rawDescriptors, offset + 6)
                val intfProtocol = u8(rawDescriptors, offset + 7)
                isAudioControlInterface =
                    intfClass == USB_CLASS_AUDIO && intfSubClass == USB_SUBCLASS_AUDIOCONTROL
                if (isAudioControlInterface) isUac2 = intfProtocol == UAC2_PROTOCOL
            } else if (descType == DESC_TYPE_CS_INTERFACE && isAudioControlInterface && length >= 4) {
                parseEntity(rawDescriptors, offset, length, isUac2)?.let { entities[it.id] = it }

                if (u8(rawDescriptors, offset + 2) == UAC_SUBTYPE_FEATURE_UNIT) {
                    val unit = if (isUac2) {
                        parseUac2FeatureUnit(rawDescriptors, offset, length, currentInterfaceNumber)
                    } else {
                        parseUac1FeatureUnit(rawDescriptors, offset, length, currentInterfaceNumber)
                    }
                    if (unit != null) results.add(unit)
                }
            }

            offset += length
        }

        val playbackIds = findPlaybackFeatureUnits(entities)
        return results.map { unit ->
            val tagged = unit.copy(isPlayback = playbackIds?.contains(unit.unitId))
            AppLogger.i(TAG, "Feature Unit $tagged")
            tagged
        }
    }

    /** Reads the id, upstream sources and terminal type of an AudioControl descriptor. */
    private fun parseEntity(d: ByteArray, off: Int, len: Int, isUac2: Boolean): AudioEntity? {
        val subtype = u8(d, off + 2)
        fun pins(countAt: Int): List<Int> {
            if (countAt >= off + len) return emptyList()
            val n = u8(d, countAt)
            return (0 until n).mapNotNull { i ->
                val at = countAt + 1 + i
                if (at < off + len) u8(d, at) else null
            }
        }
        return when (subtype) {
            UAC_SUBTYPE_INPUT_TERMINAL ->
                if (len >= 6) AudioEntity(u8(d, off + 3), subtype, emptyList(), u16(d, off + 4)) else null
            UAC_SUBTYPE_OUTPUT_TERMINAL ->
                if (len >= 8) AudioEntity(u8(d, off + 3), subtype, listOf(u8(d, off + 7)), u16(d, off + 4)) else null
            UAC_SUBTYPE_MIXER_UNIT, UAC_SUBTYPE_SELECTOR_UNIT ->
                if (len >= 5) AudioEntity(u8(d, off + 3), subtype, pins(off + 4)) else null
            UAC_SUBTYPE_FEATURE_UNIT ->
                if (len >= 5) AudioEntity(u8(d, off + 3), subtype, listOf(u8(d, off + 4))) else null
            UAC_SUBTYPE_07 -> when {
                isUac2 && len >= 7 -> AudioEntity(u8(d, off + 3), subtype, listOf(u8(d, off + 6)))
                !isUac2 && len >= 7 -> AudioEntity(u8(d, off + 3), subtype, pins(off + 6))
                else -> null
            }
            UAC_SUBTYPE_08 ->
                if (len >= 7) AudioEntity(u8(d, off + 3), subtype, pins(off + 6)) else null
            UAC2_SUBTYPE_EXTENSION_UNIT ->
                if (isUac2 && len >= 7) AudioEntity(u8(d, off + 3), subtype, pins(off + 6)) else null
            UAC2_SUBTYPE_SAMPLE_RATE_CONVERTER ->
                if (isUac2 && len >= 5) AudioEntity(u8(d, off + 3), subtype, listOf(u8(d, off + 4))) else null
            else -> null
        }
    }

    /**
     * Returns the ids of Feature Units on a path from the USB audio stream (an
     * Input Terminal of type USB streaming) to a physical output (an Output
     * Terminal of any other type, e.g. headphones). Returns null if no such
     * path exists, meaning the topology could not be traced.
     */
    private fun findPlaybackFeatureUnits(entities: Map<Int, AudioEntity>): Set<Int>? {
        val outputs = entities.values.filter {
            it.subtype == UAC_SUBTYPE_OUTPUT_TERMINAL && it.terminalType != TERMINAL_USB_STREAMING
        }
        val found = mutableSetOf<Int>()
        var anyPath = false

        fun walk(id: Int, path: List<Int>, depth: Int) {
            if (depth > 16 || id in path) return
            val entity = entities[id] ?: return
            val newPath = path + id
            if (entity.subtype == UAC_SUBTYPE_INPUT_TERMINAL) {
                if (entity.terminalType == TERMINAL_USB_STREAMING) {
                    anyPath = true
                    newPath.forEach { step ->
                        if (entities[step]?.subtype == UAC_SUBTYPE_FEATURE_UNIT) found.add(step)
                    }
                }
                return
            }
            entity.sources.forEach { walk(it, newPath, depth + 1) }
        }

        outputs.forEach { walk(it.id, emptyList(), 0) }
        return if (anyPath) found else null
    }

    internal fun parseUac1FeatureUnit(d: ByteArray, off: Int, len: Int, intf: Int): ParsedFeatureUnit? {
        if (len < 7) return null
        val unitId = u8(d, off + 3)
        val controlSize = u8(d, off + 5)
        if (controlSize == 0) return null
        val entries = (len - 7) / controlSize
        val settable = mutableListOf<Int>()
        for (ch in 0 until entries) {
            val start = off + 6 + ch * controlSize
            // bmaControls is little-endian; the volume bit (D1) is in the first byte
            if (u8(d, start) and 0x02 != 0) settable.add(ch)
        }
        return ParsedFeatureUnit(unitId, intf, isUac2 = false, settable, emptyList())
    }

    internal fun parseUac2FeatureUnit(d: ByteArray, off: Int, len: Int, intf: Int): ParsedFeatureUnit? {
        if (len < 6) return null
        val unitId = u8(d, off + 3)
        val entries = (len - 6) / 4
        val settable = mutableListOf<Int>()
        val readOnly = mutableListOf<Int>()
        for (ch in 0 until entries) {
            val start = off + 5 + ch * 4
            when ((u8(d, start) shr 2) and 0x03) {
                0x03 -> settable.add(ch)
                0x01 -> readOnly.add(ch)
            }
        }
        return ParsedFeatureUnit(unitId, intf, isUac2 = true, settable, readOnly)
    }

    private fun u8(d: ByteArray, i: Int): Int = d[i].toInt() and 0xFF

    private fun u16(d: ByteArray, i: Int): Int = u8(d, i) or (u8(d, i + 1) shl 8)
}
