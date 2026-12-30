package com.navagent.aura.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.navagent.aura.DeviceProfile
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** Live camera preview + still capture with CameraX (replaces NavAgent's ARKit frame grab). */
class CameraCapture(private val context: Context) {
    private var imageCapture: ImageCapture? = null
    private var provider: ProcessCameraProvider? = null
    var onStatus: ((String) -> Unit)? = null

    fun logCameras() {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            for (id in cm.cameraIdList) {
                val c = cm.getCameraCharacteristics(id)
                val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "?"
                }
                val size = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList()
                val intr = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.toList()
                val dist = c.get(CameraCharacteristics.LENS_DISTORTION)?.toList()
                val poseT = c.get(CameraCharacteristics.LENS_POSE_TRANSLATION)?.toList()
                val poseR = c.get(CameraCharacteristics.LENS_POSE_ROTATION)?.toList()
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList()
                val physIds = c.physicalCameraIds
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val jpeg = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)?.joinToString { "${it.width}x${it.height}" }
                val yuv = map?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)?.joinToString { "${it.width}x${it.height}" }
                val priv = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.joinToString { "${it.width}x${it.height}" }
                // Field of view from focal length and the physical width/height of the active area.
                val fov = if (phys != null && focal != null && focal.isNotEmpty() && size != null && active != null) {
                    val w = phys.width * active.width() / size.width
                    val h = phys.height * active.height() / size.height
                    val f = focal[0]
                    "hfov=%.1f vfov=%.1f dfov=%.1f".format(
                        Math.toDegrees(2 * Math.atan(w / (2.0 * f))),
                        Math.toDegrees(2 * Math.atan(h / (2.0 * f))),
                        Math.toDegrees(2 * Math.atan(Math.hypot(w.toDouble(), h.toDouble()) / (2.0 * f))),
                    )
                } else "fov=?"
                Log.i(TAG, "camera id=$id facing=$facing pixelArray=$size active=$active physMm=$phys focalMm=$focal $fov orientation=${c.get(CameraCharacteristics.SENSOR_ORIENTATION)}")
                Log.i(TAG, "camera id=$id caps=$caps physicalIds=$physIds intrinsics(fx,fy,cx,cy,s)=$intr distortion=$dist poseT=$poseT poseR=$poseR")
                Log.i(TAG, "camera id=$id JPEG=[$jpeg]")
                Log.i(TAG, "camera id=$id YUV=[$yuv]")
                Log.i(TAG, "camera id=$id PRIVATE=[$priv]")
            }
        } catch (e: Exception) {
            Log.e(TAG, "camera list failed", e)
        }
    }

    /**
     * Binds the Aura's color camera (Camera2 id "0", 1920x1080 16:9) at full sensor output.
     * CameraX defaults to 4:3, which cropped 1920x1080 down to 1440x1080, so force 16:9 + highest.
     * Ids 1/5 are monochrome tracking composites and 11 is depth; we never pick those.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun start(owner: LifecycleOwner, previewView: PreviewView?) {
        logCameras()
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                // Whole sensor frame: 16:9 on Aura, 4:3 on RayNeo X3 (see DeviceProfile).
                val size = DeviceProfile.CAPTURE_SIZE
                val fullFrame = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        if (DeviceProfile.CAMERA_16_9) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                        else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        if (size == null) ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY
                        else ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
                // See-through glasses (RayNeo) don't need a preview: bind only the still capture.
                val preview = previewView?.let { pv ->
                    Preview.Builder().setResolutionSelector(fullFrame).build().also { it.surfaceProvider = pv.surfaceProvider }
                }
                val capture = ImageCapture.Builder()
                    .setResolutionSelector(fullFrame)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .build()
                val colorCamera = CameraSelector.Builder()
                    .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == COLOR_CAMERA_ID } }
                    .build()
                val selector = if (p.hasCamera(colorCamera)) colorCamera else CameraSelector.DEFAULT_BACK_CAMERA
                p.unbindAll()
                if (preview != null) p.bindToLifecycle(owner, selector, preview, capture)
                else p.bindToLifecycle(owner, selector, capture)
                imageCapture = capture
                Log.i(TAG, "camera bound: id=$COLOR_CAMERA_ID capture=${capture.resolutionInfo?.resolution} preview=${preview?.resolutionInfo?.resolution}")
                onStatus?.invoke("Camera on · ${capture.resolutionInfo?.resolution}")
            } catch (e: Exception) {
                Log.e(TAG, "camera start failed", e)
                onStatus?.invoke("Camera failed: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /** Captures one still, rotated upright. */
    suspend fun takePicture(): Bitmap = suspendCancellableCoroutine { cont ->
        val capture = imageCapture ?: run {
            cont.resumeWithException(IllegalStateException("Camera not ready")); return@suspendCancellableCoroutine
        }
        capture.takePicture(ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val bmp = image.toBitmap()
                    val rot = image.imageInfo.rotationDegrees
                    Log.i(TAG, "captured ${bmp.width}x${bmp.height} rotation=$rot")
                    val upright = if (rot == 0) bmp else
                        Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, true)
                    cont.resume(upright)
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                } finally {
                    image.close()
                }
            }

            override fun onError(exception: ImageCaptureException) = cont.resumeWithException(exception)
        })
    }

    fun stop() {
        provider?.unbindAll()
        imageCapture = null
    }

    companion object {
        const val TAG = "NavAgentAura"
        const val COLOR_CAMERA_ID = "0"

        /**
         * Nominal optics of camera 0 as reported by the Aura HAL (focal 2.4 mm, sensor 3.2x2.4 mm).
         * The 4:3 sensor size vs 16:9 output is inconsistent and there is no lens calibration,
         * so these are estimates until measured.
         */
        const val NOMINAL_FOCAL_MM = 2.4
        const val NOMINAL_HFOV_DEG = 67.4
    }
}
