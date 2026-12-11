package zx.offical.click.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.TotalCaptureResult
import android.util.Log
import android.util.Range
import android.util.Rational
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import java.util.concurrent.TimeUnit

enum class Aspect(val label: String, val heightOverWidth: Float) {
    FOUR_THREE("4:3", 4f / 3f),
    WIDE("16:9", 16f / 9f),
    SQUARE("1:1", 1f)
}

/** White balance presets mapped onto CONTROL_AWB_MODE. */
enum class WhiteBalance(val label: String, val mode: Int) {
    AUTO("Auto", CameraMetadata.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("Daylight", CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("Cloudy", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    TUNGSTEN("Tungsten", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("Fluorescent", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT)
}

/** Video stabilization: electronic (EIS) or lens-shift optical (OIS). */
enum class Stabilization(val label: String) {
    OFF("Off"),
    STANDARD("Standard"),
    OPTICAL("Optical")
}

/** Shutter speeds offered in the pro sheet, in nanoseconds. */
val SHUTTER_STOPS: List<Pair<String, Long>> = listOf(
    "1/1000" to 1_000_000L,
    "1/500" to 2_000_000L,
    "1/250" to 4_000_000L,
    "1/125" to 8_000_000L,
    "1/60" to 16_666_667L,
    "1/30" to 33_333_333L,
    "1/15" to 66_666_667L,
    "1/8" to 125_000_000L,
    "1/4" to 250_000_000L,
    "1/2" to 500_000_000L,
    "1s" to 1_000_000_000L
)

data class CameraConfig(
    val video: Boolean,
    val front: Boolean,
    val aspect: Aspect,
    val quality: Quality,
    val fps: Int,
    val mirrorSelfie: Boolean,
    val fastShutter: Boolean,
    val stabilization: Stabilization = Stabilization.OFF
)

/** Owns every CameraX object. Only the use cases for the current mode are bound. */
@SuppressLint("UnsafeOptInUsageError")
class CameraEngine(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onZoomChanged: (min: Float, max: Float, current: Float) -> Unit
) {
    private var provider: ProcessCameraProvider? = null
    private var starting = false
    private var camera: Camera? = null
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    // Pro controls. They survive a rebind and are re-applied by applyControls().
    var iso: Int? = null
    var shutterNs: Long? = null
    var whiteBalance: WhiteBalance = WhiteBalance.AUTO
    var stabilization: Stabilization = Stabilization.OFF
    private var videoBound = false

    /** True once the user long-pressed to lock exposure and focus. */
    var aeAfLocked = false
        private set
    private var aeLockActive = false

    /** Last values picked by auto exposure; the base for one-sided manual control. */
    @Volatile private var autoIso = 0
    @Volatile private var autoExposureNs = 0L

    var imageCapture: ImageCapture? = null
        private set
    var videoCapture: VideoCapture<Recorder>? = null
        private set

    /** Surface.ROTATION_* matching how the phone is physically held. */
    var rotation: Int = Surface.ROTATION_0
        set(value) {
            field = value
            imageCapture?.targetRotation = value
            videoCapture?.targetRotation = value
        }

    val isReady get() = camera != null
    val hasFlashUnit get() = camera?.cameraInfo?.hasFlashUnit() == true

    private val zoomObserver = Observer<ZoomState> {
        onZoomChanged(it.minZoomRatio, it.maxZoomRatio, it.zoomRatio)
    }

    fun start(onReady: () -> Unit, onError: () -> Unit) {
        if (provider != null) {
            onReady()
            return
        }
        if (starting) return
        starting = true
        val fail = { e: Exception ->
            Log.e(TAG, "Camera provider failed", e)
            starting = false
            onError()
        }
        try {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                {
                    try {
                        provider = future.get()
                        starting = false
                        onReady()
                    } catch (e: Exception) {
                        fail(e)
                    }
                },
                ContextCompat.getMainExecutor(context)
            )
        } catch (e: Exception) {
            fail(e)
        }
    }

    fun hasLens(front: Boolean): Boolean = try {
        provider?.hasCamera(selector(front)) == true
    } catch (_: Exception) {
        false
    }

    private fun selector(front: Boolean) =
        if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

    /** Returns false if this device rejects the requested combination. */
    fun bind(config: CameraConfig): Boolean {
        if (bindOnce(config)) return true
        // Some devices reject stabilized streams; retry plain before giving up.
        if (config.video && config.stabilization != Stabilization.OFF) {
            if (bindOnce(config.copy(stabilization = Stabilization.OFF))) {
                stabilization = Stabilization.OFF
                return true
            }
        }
        return false
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindOnce(config: CameraConfig): Boolean {
        val cameraProvider = provider ?: return false
        release()
        stabilization = config.stabilization
        videoBound = config.video

        // Video is always 16:9; photos follow the chosen ratio (1:1 crops a 4:3 stream).
        val wide = config.video || config.aspect == Aspect.WIDE
        val ratio =
            if (wide) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
            else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY

        return try {
            // PreviewView mirrors the front camera by itself, so no manual flip here.
            val previewBuilder = Preview.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build()
                )
            // Watches auto exposure so manual ISO / shutter can start from what AE chose.
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (result.get(CaptureResult.CONTROL_AE_MODE) ==
                            CameraMetadata.CONTROL_AE_MODE_OFF
                        ) return
                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { autoIso = it }
                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { autoExposureNs = it }
                    }
                }
            )
            val preview = previewBuilder.build()
            val group = UseCaseGroup.Builder().addUseCase(preview)

            if (config.video) {
                val recorder = Recorder.Builder()
                    .setAspectRatio(AspectRatio.RATIO_16_9)
                    .setQualitySelector(
                        QualitySelector.from(
                            config.quality,
                            FallbackStrategy.higherQualityOrLowerThan(config.quality)
                        )
                    )
                    .build()
                val builder = VideoCapture.Builder(recorder)
                    .setMirrorMode(
                        if (config.mirrorSelfie) MirrorMode.MIRROR_MODE_ON_FRONT_ONLY
                        else MirrorMode.MIRROR_MODE_OFF
                    )
                frameRateRange(config.front, config.fps)?.let { builder.setTargetFrameRate(it) }
                videoCapture = builder.build().also {
                    it.targetRotation = rotation
                    group.addUseCase(it)
                }
            } else {
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(
                        if (config.fastShutter) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                        else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                    )
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(ratio)
                            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                            .build()
                    )
                    .setTargetRotation(rotation)
                    .build()
                    .also { group.addUseCase(it) }
                if (config.aspect == Aspect.SQUARE) {
                    group.setViewPort(
                        ViewPort.Builder(Rational(1, 1), Surface.ROTATION_0).build()
                    )
                }
            }

            preview.setSurfaceProvider(previewView.surfaceProvider)
            val bound = cameraProvider.bindToLifecycle(owner, selector(config.front), group.build())
            camera = bound
            aeAfLocked = false
            aeLockActive = false
            bound.cameraInfo.zoomState.observe(owner, zoomObserver)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Binding failed for $config", e)
            release()
            false
        }
    }

    fun release() {
        camera?.cameraInfo?.zoomState?.removeObserver(zoomObserver)
        camera = null
        aeAfLocked = false
        aeLockActive = false
        imageCapture = null
        videoCapture = null
        provider?.unbindAll()
    }

    // ------------------------------------------------------------ Capabilities

    @Suppress("DEPRECATION")
    fun supportedQualities(): List<Quality> {
        val info = camera?.cameraInfo ?: return emptyList()
        return try {
            QualitySelector.getSupportedQualities(info)
        } catch (e: Exception) {
            Log.w(TAG, "Quality query failed", e)
            emptyList()
        }
    }

    private fun frameRateRanges(front: Boolean): Set<Range<Int>> = try {
        val info = provider?.availableCameraInfos?.let { selector(front).filter(it).firstOrNull() }
        info?.supportedFrameRateRanges ?: emptySet()
    } catch (e: Exception) {
        Log.w(TAG, "Frame rate query failed", e)
        emptySet()
    }

    /** Prefer a locked rate, otherwise the narrowest range that tops out at [fps]. */
    private fun frameRateRange(front: Boolean, fps: Int): Range<Int>? =
        frameRateRanges(front).filter { it.upper == fps }.maxByOrNull { it.lower }

    fun supportedFps(front: Boolean): List<Int> {
        val tops = frameRateRanges(front).map { it.upper }.toSet()
        return listOf(24, 30, 60).filter { it == 30 || it in tops }
    }

    // ----------------------------------------------------------------- Controls

    fun setZoom(ratio: Float) {
        val current = camera ?: return
        val state = current.cameraInfo.zoomState.value ?: return
        current.cameraControl.setZoomRatio(ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio))
    }

    fun zoomBy(factor: Float) {
        val state = camera?.cameraInfo?.zoomState?.value ?: return
        setZoom(state.zoomRatio * factor)
    }

    fun setTorch(on: Boolean) {
        if (hasFlashUnit) camera?.cameraControl?.enableTorch(on)
    }

    fun focusAt(x: Float, y: Float) {
        val current = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        )
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        if (current.cameraInfo.isFocusMeteringSupported(action)) {
            current.cameraControl.startFocusAndMetering(action)
        }
    }

    fun exposureRange(): IntRange {
        val state = camera?.cameraInfo?.exposureState ?: return 0..0
        if (!state.isExposureCompensationSupported) return 0..0
        return state.exposureCompensationRange.lower..state.exposureCompensationRange.upper
    }

    fun setExposure(index: Int) {
        if (index in exposureRange()) camera?.cameraControl?.setExposureCompensationIndex(index)
    }

    // ------------------------------------------------------------ AE / AF lock

    /**
     * Focuses at the point, then freezes focus, exposure and white balance until
     * [unlockAeAf] is called. Returns false when the camera cannot meter there.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun lockAeAf(x: Float, y: Float): Boolean {
        val current = camera ?: return false
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or
                FocusMeteringAction.FLAG_AWB
        )
            .disableAutoCancel()
            .build()
        aeAfLocked = true
        aeLockActive = false
        if (current.cameraInfo.isFocusMeteringSupported(action)) {
            val future = current.cameraControl.startFocusAndMetering(action)
            // Freeze exposure only after metering has settled on the chosen point.
            future.addListener({
                if (aeAfLocked && camera === current) {
                    aeLockActive = true
                    applyControls()
                }
            }, mainExecutor)
        } else {
            aeLockActive = true
            applyControls()
        }
        return true
    }

    fun unlockAeAf() {
        if (!aeAfLocked) return
        aeAfLocked = false
        aeLockActive = false
        applyControls()
        camera?.cameraControl?.cancelFocusAndMetering()
    }

    // ---------------------------------------------------------- Pro capabilities

    private fun infoFor(front: Boolean): CameraInfo? = try {
        provider?.availableCameraInfos?.let { selector(front).filter(it).firstOrNull() }
    } catch (e: Exception) {
        null
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun <T> characteristic(key: CameraCharacteristics.Key<T>, info: CameraInfo? = camera?.cameraInfo): T? =
        try {
            info?.let { Camera2CameraInfo.from(it).getCameraCharacteristic(key) }
        } catch (e: Exception) {
            null
        }

    private fun hasManualSensor(): Boolean =
        characteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true

    /** ISO stops this sensor accepts; empty when manual control is unsupported. */
    fun isoStops(): List<Int> {
        if (!hasManualSensor()) return emptyList()
        val range = characteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: return emptyList()
        return listOf(50, 100, 200, 400, 800, 1600, 3200, 6400)
            .filter { it >= range.lower && it <= range.upper }
    }

    /** Shutter speeds this sensor accepts, optionally capped for smooth video. */
    fun shutterStops(maxNs: Long = Long.MAX_VALUE): List<Pair<String, Long>> {
        if (!hasManualSensor()) return emptyList()
        val range = characteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: return emptyList()
        return SHUTTER_STOPS.filter { it.second >= range.lower && it.second <= range.upper && it.second <= maxNs }
    }

    fun whiteBalanceModes(): List<WhiteBalance> {
        val modes = characteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            ?.toList() ?: return listOf(WhiteBalance.AUTO)
        return WhiteBalance.values().filter { it == WhiteBalance.AUTO || it.mode in modes }
    }

    fun stabilizationModes(front: Boolean): List<Stabilization> {
        val info = infoFor(front) ?: camera?.cameraInfo
        val list = mutableListOf(Stabilization.OFF)
        val eis = characteristic(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, info)
        if (eis?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
            list += Stabilization.STANDARD
        }
        val ois = characteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, info)
        if (ois?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
            list += Stabilization.OPTICAL
        }
        return list
    }

    /** True while ISO or shutter is manual (auto exposure is off). */
    val isManualExposure get() = iso != null || shutterNs != null

    // -------------------------------------------------------------- Pro control

    /**
     * Pairs ISO and shutter. If only one is chosen the other is derived from the
     * brightness auto exposure had just picked, so the picture does not jump.
     */
    private fun resolveManual(): Pair<Int, Long>? {
        val chosenIso = iso
        val chosenShutter = shutterNs
        if (chosenIso == null && chosenShutter == null) return null

        val isoRange = characteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val timeRange = characteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val baseIso = if (autoIso > 0) autoIso else 200
        val baseTime = if (autoExposureNs > 0) autoExposureNs else DEFAULT_SHUTTER_NS
        val product = baseIso.toDouble() * baseTime.toDouble()

        var outIso: Int
        var outTime: Long
        if (chosenIso != null && chosenShutter != null) {
            outIso = chosenIso
            outTime = chosenShutter
        } else if (chosenIso != null) {
            outIso = chosenIso
            outTime = (product / chosenIso).toLong().coerceAtMost(MAX_DERIVED_SHUTTER_NS)
        } else {
            outTime = chosenShutter!!
            outIso = (product / outTime).toInt()
        }
        if (isoRange != null) outIso = outIso.coerceIn(isoRange.lower, isoRange.upper)
        if (timeRange != null) outTime = outTime.coerceIn(timeRange.lower, timeRange.upper)
        return outIso to outTime
    }

    /** Re-sends every pro option (exposure, white balance, stabilization, lock). */
    @SuppressLint("UnsafeOptInUsageError")
    @OptIn(ExperimentalCamera2Interop::class)
    fun applyControls() {
        val control = camera?.cameraControl ?: return
        val camera2 = Camera2CameraControl.from(control)
        val options = CaptureRequestOptions.Builder()
        var any = false

        val manual = resolveManual()
        if (manual != null) {
            options.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF
            )
            options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, manual.first)
            options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, manual.second)
            any = true
        } else if (aeLockActive &&
            characteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) != false
        ) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
            any = true
        }

        if (whiteBalance != WhiteBalance.AUTO) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, whiteBalance.mode)
            any = true
        } else if (aeLockActive &&
            characteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) != false
        ) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            any = true
        }

        when (if (videoBound) stabilization else Stabilization.OFF) {
            Stabilization.STANDARD -> {
                options.setCaptureRequestOption(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                )
                any = true
            }
            Stabilization.OPTICAL -> {
                options.setCaptureRequestOption(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
                any = true
            }
            Stabilization.OFF -> Unit
        }

        if (any) camera2.setCaptureRequestOptions(options.build())
        else camera2.clearCaptureRequestOptions()
    }

    private companion object {
        const val TAG = "Click"
        const val DEFAULT_SHUTTER_NS = 16_666_667L
        const val MAX_DERIVED_SHUTTER_NS = 100_000_000L
    }
}
