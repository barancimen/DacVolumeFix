package com.wrick.DacVolumeFix.usb

import com.wrick.DacVolumeFix.util.AppLogger

/**
 * Thin wrapper over the native USBDEVFS_CONNECT helper (see src/main/cpp/usbdevfs.c).
 */
object UsbDevfs {
    private const val TAG = "UsbDevfs"

    private val loaded: Boolean = try {
        System.loadLibrary("usbdevfs")
        true
    } catch (t: Throwable) {
        AppLogger.e(TAG, "Could not load native usbdevfs helper: ${t.message}", t)
        false
    }

    @JvmStatic
    private external fun nativeReattachKernelDriver(fd: Int, interfaceNumber: Int): Int

    /**
     * Gives the interface back to the kernel audio driver.
     * Returns the ioctl result (>= 0 on success, -errno on failure), or null if
     * the native helper is unavailable.
     */
    fun reattachKernelDriver(fd: Int, interfaceNumber: Int): Int? {
        if (!loaded) return null
        return try {
            nativeReattachKernelDriver(fd, interfaceNumber)
        } catch (t: Throwable) {
            AppLogger.e(TAG, "reattachKernelDriver failed: ${t.message}", t)
            null
        }
    }
}
