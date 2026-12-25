package com.purebrowser.qr

import android.Manifest
import android.app.Application
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.util.Size
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.ShadowCameraManager
import org.robolectric.shadows.StreamConfigurationMapBuilder
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [QrCameraControllerTest.DeferredCameraManager::class])
class QrCameraControllerTest {
    /** Keep Camera2's asynchronous open pending until the test delivers its callback. */
    @Implements(CameraManager::class)
    class DeferredCameraManager : ShadowCameraManager() {
        val pending = mutableListOf<Pair<Handler, Runnable>>()
        val devices = mutableListOf<CameraDevice>()
        @Implementation
        fun openCamera(id: String, callback: CameraDevice.StateCallback, handler: Handler) {
            devices += super.openCameraDeviceUserAsync(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    pending += handler to Runnable { callback.onOpened(camera) }
                }
                override fun onDisconnected(camera: CameraDevice) { handler.post { callback.onDisconnected(camera) } }
                override fun onError(camera: CameraDevice, error: Int) { handler.post { callback.onError(camera, error) } }
            }, Executor { it.run() }, 0, 34)
        }
        fun deliver() {
            pending.toList().also { pending.clear() }.forEach { (handler, callback) ->
                assertTrue("Camera callback worker must still be alive", handler.post(callback))
                shadowOf(handler.looper).idle()
            }
        }
    }

    private class Texture : SurfaceTexture(0) {
        var releases = 0
        override fun release() { releases++; super.release() }
    }
    private lateinit var controller: QrCameraController
    private lateinit var worker: Handler
    private lateinit var manager: DeferredCameraManager
    private val errors = mutableListOf<Unit>()
    private var closed = false

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        manager = shadowOf(app.getSystemService(CameraManager::class.java)) as DeferredCameraManager
        val characteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        shadowOf(characteristics).apply {
            set(CameraCharacteristics.LENS_FACING, CameraCharacteristics.LENS_FACING_BACK)
            set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
                StreamConfigurationMapBuilder.newBuilder()
                    .addOutputSize(ImageFormat.YUV_420_888, Size(640, 480))
                    .addOutputSize(Size(640, 480)).build())
        }
        manager.addCamera("0", characteristics)
        controller = QrCameraController(app, {}, { errors += Unit }, {})
        worker = QrCameraController::class.java.getDeclaredField("worker").run {
            isAccessible = true; get(controller) as Handler
        }
        shadowOf(worker.looper).pause()
    }

    @After fun cleanup() {
        if (!closed) close()
        manager.deliver()
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun close() {
        closed = true
        controller.close()
        shadowOf(worker.looper).idle()
    }

    private fun open(texture: Texture = Texture()): Texture {
        val pendingBefore = manager.pending.size
        controller.preview.surfaceTextureListener!!.onSurfaceTextureAvailable(texture, 640, 480)
        controller.resume()
        shadowOf(worker.looper).idle()
        assertEquals(pendingBefore + 1, manager.pending.size)
        return texture
    }

    private fun assertClosed(device: CameraDevice) {
        assertThrows(IllegalStateException::class.java) {
            device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        }
    }

    @Test fun destructionTransfersReleaseToWorkerAndLateOpenIsClosed() {
        val texture = open()
        val listener = controller.preview.surfaceTextureListener!!
        assertFalse(listener.onSurfaceTextureDestroyed(texture))
        assertEquals(0, texture.releases)
        shadowOf(worker.looper).idle()
        assertEquals(1, texture.releases)
        manager.deliver()
        assertClosed(manager.devices.single())
        assertTrue(errors.isEmpty())
    }

    @Test fun exitingBeforeOpenReturnsKeepsWorkerUntilDeviceCanBeClosed() {
        open()
        close()
        assertFalse(worker.looper.thread.state == Thread.State.TERMINATED)
        manager.deliver()
        assertClosed(manager.devices.single())
        assertTrue(errors.isEmpty())
    }

    @Test fun aSurfaceRecreatedWhileOpeningCanStartItsOwnCapture() {
        val old = open()
        val listener = controller.preview.surfaceTextureListener!!
        listener.onSurfaceTextureDestroyed(old)
        val replacement = Texture()
        listener.onSurfaceTextureAvailable(replacement, 640, 480)
        shadowOf(worker.looper).idle()
        assertEquals(1, manager.devices.size)
        manager.deliver()
        assertEquals(2, manager.devices.size)
        manager.deliver()
        assertClosed(manager.devices.first())
        assertNotNull(manager.devices.last().createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW))
        controller.pause()
        shadowOf(worker.looper).idle()
        assertClosed(manager.devices.last())
        assertEquals(0, replacement.releases)
        assertTrue(errors.isEmpty())
    }
}
