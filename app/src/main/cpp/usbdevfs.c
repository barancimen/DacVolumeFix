// Small JNI helper: re-attach the kernel driver (snd-usb-audio) to one USB
// interface after the app has force-claimed it to send a volume command.
//
// Android's UsbDeviceConnection.claimInterface(intf, force = true) detaches the
// kernel driver with USBDEVFS_DISCONNECT but offers no Java API to put it back.
// Without this, the phone loses its audio output until the adapter is replugged.
// This mirrors libusb_attach_kernel_driver(): USBDEVFS_IOCTL + USBDEVFS_CONNECT.
// Unlike USBDEVFS_RESET, it does not reset the adapter, so the volume just
// written is kept and Android does not see a detach/attach (no re-run loop).

#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <stddef.h>
#include <sys/ioctl.h>

JNIEXPORT jint JNICALL
Java_com_wrick_DacVolumeFix_usb_UsbDevfs_nativeReattachKernelDriver(
        JNIEnv *env, jclass clazz, jint fd, jint interfaceNumber) {
    (void) env;
    (void) clazz;
    struct usbdevfs_ioctl command;
    command.ifno = interfaceNumber;
    command.ioctl_code = USBDEVFS_CONNECT;
    command.data = NULL;
    int result = ioctl(fd, USBDEVFS_IOCTL, &command);
    return result < 0 ? -errno : result;
}

// Last resort: USBDEVFS_RESET, so the kernel re-probes the adapter.
// (The original app called this through reflection on hidden Android APIs,
// which recent Android versions block.)
JNIEXPORT jint JNICALL
Java_com_wrick_DacVolumeFix_usb_UsbDevfs_nativeResetDevice(
        JNIEnv *env, jclass clazz, jint fd) {
    (void) env;
    (void) clazz;
    int result = ioctl(fd, USBDEVFS_RESET, 0);
    return result < 0 ? -errno : result;
}
