// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.camera.camera2

import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Camera2FailureClassificationTest {
    @Test
    fun cameraContentionAndDisconnectClassifyAsTransientBusyWhilePolicyAndHardwareFaultsDoNot() {
        assertTrue(Camera2StillCamera.isCameraAccessBusyReason(CameraAccessException.CAMERA_IN_USE))
        assertTrue(Camera2StillCamera.isCameraAccessBusyReason(CameraAccessException.MAX_CAMERAS_IN_USE))
        assertTrue(Camera2StillCamera.isCameraAccessBusyReason(CameraAccessException.CAMERA_DISCONNECTED))
        assertFalse(Camera2StillCamera.isCameraAccessBusyReason(CameraAccessException.CAMERA_DISABLED))
        assertFalse(Camera2StillCamera.isCameraAccessBusyReason(CameraAccessException.CAMERA_ERROR))

        assertTrue(Camera2StillCamera.classifyDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_IN_USE).transientBusy)
        assertTrue(Camera2StillCamera.classifyDeviceError(CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE).transientBusy)
        assertFalse(Camera2StillCamera.classifyDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_DISABLED).transientBusy)
        assertFalse(Camera2StillCamera.classifyDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_DEVICE).transientBusy)
        assertFalse(Camera2StillCamera.classifyDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_SERVICE).transientBusy)

        assertTrue(Camera2StillCamera.classifyDisconnected().transientBusy)
        assertFalse(Camera2StillCamera.classifyException(IllegalStateException("no rear camera")).transientBusy)
    }
}
