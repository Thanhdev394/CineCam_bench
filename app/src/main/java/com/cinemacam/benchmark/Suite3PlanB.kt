package com.cinemacam.benchmark

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import kotlinx.coroutines.delay
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

object Suite3PlanB {

    private const val CAPTURE_DURATION_NS = 5_000_000_000L // 5.0 seconds elapsed sensor time
    private const val WALL_TIMEOUT_MS = 11_000L
    private const val CURVE_POINTS = 64
    private const val CURVE_TOLERANCE = 0.005f

    suspend fun run(
        context: Context,
        suite1: Suite1Output,
        hasCameraPermission: Boolean,
        log: (String) -> Unit
    ): Suite3Output {
        val sb = StringBuilder()
        sb.appendLine("> Note: Suite 3 runs two strictly separate 5-second sessions (3A: 10-bit HLG10 on API 33+, 3B: `TONEMAP_MODE_CONTRAST_CURVE` with Rust 64-point LogC4 curve). HLG10 and ARRI LogC4 are different transfer functions. LogC4 is a transfer function: an ISP contrast curve is NOT a verified AWG4 gamut transform or true scene-linear LogC4, and `CaptureResult` echo is necessary metadata evidence, not proof of pixel transfer function.")
        sb.appendLine()

        if (!hasCameraPermission) {
            sb.appendLine("- **SKIPPED (WARN):** `CAMERA` permission was not granted.")
            return Suite3Output(
                markdown = sb.toString().trimEnd(),
                hlg10Badge = BadgeStatus.WARN,
                customCurveBadge = BadgeStatus.WARN
            )
        }

        // Session 3A: HLG10 (API 33+)
        val (hlgBadge, hlgMd) = runHlg10Session(context, suite1, log)
        sb.appendLine(hlgMd)
        sb.appendLine()

        // Ensure complete camera teardown between separate sessions
        delay(350L)

        // Session 3B: TONEMAP_MODE_CONTRAST_CURVE with Rust 64-point LogC4 curve
        val (curveBadge, curveMd) = runCustomLogC4CurveSession(context, suite1, log)
        sb.appendLine(curveMd)

        return Suite3Output(
            markdown = sb.toString().trimEnd(),
            hlg10Badge = hlgBadge,
            customCurveBadge = curveBadge
        )
    }

    private suspend fun runHlg10Session(
        context: Context,
        suite1: Suite1Output,
        log: (String) -> Unit
    ): Pair<BadgeStatus, String> {
        val sb = StringBuilder()
        sb.appendLine("### 3A: 10-bit `HLG10` Capture (5s, API 33+)")

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val msg = "Device API ${Build.VERSION.SDK_INT} < 33; `DynamicRangeProfiles.HLG10` requires Android 13 (API 33+)."
            log("Suite 3A: WARN — $msg")
            sb.appendLine("- **WARN:** $msg")
            return BadgeStatus.WARN to sb.toString().trimEnd()
        }

        val candidates = suite1.backCameras.filter { it.supportsHlg10 }.sortedBy { it.isPhysicalOnly }
        if (candidates.isEmpty()) {
            val msg = "No back-facing camera advertises `DynamicRangeProfiles.HLG10`."
            log("Suite 3A: WARN — $msg")
            sb.appendLine("- **WARN:** $msg")
            return BadgeStatus.WARN to sb.toString().trimEnd()
        }

        val cam = candidates.first()
        log("Suite 3A: Running 5s HLG10 session on camera ${cam.cameraId}...")

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val thread = HandlerThread("Suite3Hlg10-${cam.cameraId}").apply { start() }
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        var timingHandle = 0L

        try {
            val chars = manager.getCameraCharacteristics(cam.cameraId)
            val drp = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            val constraints = drp?.getProfileCaptureRequestConstraints(
                android.hardware.camera2.params.DynamicRangeProfiles.HLG10
            ) ?: emptySet()
            sb.appendLine("- Camera ID: `${cam.cameraId}` | HLG10 concurrent capture constraints: `${if (constraints.isEmpty()) "none" else constraints.joinToString(", ") { Camera2Helpers.dynamicRangeProfileName(it) }}`")

            // Choose compatible 10-bit format: prefer YCBCR_P010 (54) if advertised, else PRIVATE
            val p010Supported = cam.p010Sizes.isNotEmpty()
            val (chosenFormat, chosenFormatName, chosenSize) = if (p010Supported) {
                val sz = cam.p010Sizes.firstOrNull { it.first == 1920 && it.second == 1080 }
                    ?: cam.p010Sizes.firstOrNull { it.first <= 3840 && it.second <= 2160 }
                    ?: cam.p010Sizes.first()
                Triple(ImageFormat.YCBCR_P010, "YCBCR_P010", sz)
            } else {
                val sz = cam.yuvSizes.firstOrNull { it.first == 1920 && it.second == 1080 }
                    ?: cam.yuvSizes.firstOrNull { it.first <= 1920 && it.second <= 1080 }
                    ?: (1280 to 720)
                Triple(ImageFormat.PRIVATE, "PRIVATE", sz)
            }

            reader = ImageReader.newInstance(chosenSize.first, chosenSize.second, chosenFormat, 4)
            device = Camera2Helpers.openCameraSuspend(manager, cam.cameraId, handler)
            val outCfg = OutputConfiguration(reader.surface).apply {
                dynamicRangeProfile = android.hardware.camera2.params.DynamicRangeProfiles.HLG10
            }
            session = Camera2Helpers.createSessionSuspend(device, listOf(outCfg), executor)

            if (NativeBridge.isLoaded) {
                timingHandle = NativeBridge.createTiming()
            }

            val latch = CountDownLatch(1)
            val stop = AtomicBoolean(false)
            var frameCount = 0
            var startSensorTs = -1L
            var actualFormat = -1
            var actualW = 0
            var actualH = 0
            var resultCount = 0
            var captureFailures = 0

            reader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (stop.get()) return@setOnImageAvailableListener
                    frameCount += 1
                    actualFormat = img.format
                    actualW = img.width
                    actualH = img.height
                    val ts = img.timestamp
                    if (startSensorTs < 0L) startSensorTs = ts
                    if (timingHandle != 0L) {
                        NativeBridge.pushTimestamp(timingHandle, ts)
                    }
                    if (ts - startSensorTs >= CAPTURE_DURATION_NS) {
                        stop.set(true)
                        latch.countDown()
                    }
                } finally {
                    runCatching { img.close() }
                }
            }, handler)

            val cb = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    req: CaptureRequest,
                    res: TotalCaptureResult
                ) {
                    if (!stop.get()) resultCount += 1
                }

                override fun onCaptureFailed(
                    s: CameraCaptureSession,
                    req: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    captureFailures += 1
                }
            }

            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(reader.surface)
            }.build()
            session.setRepeatingRequest(req, cb, handler)

            val reachedDuration = latch.await(WALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            stop.set(true)
            runCatching { session.stopRepeating() }

            val drain = CountDownLatch(1)
            handler.post { drain.countDown() }
            drain.await(1000L, TimeUnit.MILLISECONDS)

            var durationSec = 0.0
            var avgFps = 0.0
            var invalidDeltas = 0
            if (timingHandle != 0L) {
                val stats = NativeBridge.timingSummary(timingHandle)
                durationSec = stats[1]
                avgFps = stats[2]
                invalidDeltas = stats[12].toInt()
            }

            sb.appendLine("- Output format: `$chosenFormatName` (actual code=`$actualFormat`), size=`${actualW}x${actualH}` (requested `${chosenSize.first}x${chosenSize.second}`), profile=`HLG10`")
            sb.appendLine("- Captured frames=`$frameCount`, results=`$resultCount`, failures=`$captureFailures`, duration=`${Camera2Helpers.fmt(durationSec, 3)} s`, avg=`${Camera2Helpers.fmt(avgFps, 2)} fps`, invalidDeltas=`$invalidDeltas`, reached5s=`$reachedDuration`")

            val badge = when {
                frameCount == 0 -> BadgeStatus.FAIL
                invalidDeltas > 0 || durationSec < 4.5 -> BadgeStatus.WARN
                p010Supported && actualFormat == ImageFormat.YCBCR_P010 -> BadgeStatus.PASS
                else -> BadgeStatus.WARN // PRIVATE format accepted HLG10 profile without CPU-verified P010 planes
            }
            sb.appendLine("- 3A Badge: `${badge.displayLabel}`")
            log("Suite 3A complete: ${badge.displayLabel} ($frameCount frames, ${Camera2Helpers.fmt(avgFps, 1)} fps)")
            return badge to sb.toString().trimEnd()
        } catch (t: Throwable) {
            sb.appendLine("- **FAIL:** HLG10 session failed despite being advertised: `${t::class.java.simpleName}: ${t.message}`")
            log("Suite 3A error: ${t::class.java.simpleName}: ${t.message}")
            return BadgeStatus.FAIL to sb.toString().trimEnd()
        } finally {
            if (timingHandle != 0L) runCatching { NativeBridge.destroyTiming(timingHandle) }
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching {
                thread.quitSafely()
                thread.join(1000L)
            }
        }
    }

    private suspend fun runCustomLogC4CurveSession(
        context: Context,
        suite1: Suite1Output,
        log: (String) -> Unit
    ): Pair<BadgeStatus, String> {
        val sb = StringBuilder()
        sb.appendLine("### 3B: ISP `TONEMAP_MODE_CONTRAST_CURVE` (Rust 64-point LogC4 Curve, 5s)")

        if (!NativeBridge.isLoaded) {
            sb.appendLine("- **FAIL:** Native library unavailable for `NativeBridge.logc4Curve(64)`.")
            return BadgeStatus.FAIL to sb.toString().trimEnd()
        }

        val orderedCams = suite1.backCameras.sortedBy { it.isPhysicalOnly }
        val cam = orderedCams.firstOrNull {
            it.supportsContrastCurve && (it.tonemapMaxCurvePoints ?: 0) >= CURVE_POINTS
        } ?: orderedCams.firstOrNull()

        if (cam == null) {
            sb.appendLine("- **WARN:** No back-facing camera available.")
            return BadgeStatus.WARN to sb.toString().trimEnd()
        }

        val maxPts = cam.tonemapMaxCurvePoints
        if (!cam.supportsContrastCurve || maxPts == null || maxPts < CURVE_POINTS) {
            val reason = "Camera `${cam.cameraId}` supportsContrastCurve=${cam.supportsContrastCurve}, `TONEMAP_MAX_CURVE_POINTS`=${maxPts ?: "unknown"} (requires >= $CURVE_POINTS; spec forbids silently reducing 64-point requirement)."
            log("Suite 3B: WARN — $reason")
            sb.appendLine("- **WARN:** $reason")
            return BadgeStatus.WARN to sb.toString().trimEnd()
        }

        log("Suite 3B: Running 5s TONEMAP_MODE_CONTRAST_CURVE (64-pt LogC4) on camera ${cam.cameraId}...")

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val thread = HandlerThread("Suite3Tonemap-${cam.cameraId}").apply { start() }
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        var timingHandle = 0L

        try {
            val curveFloats = NativeBridge.logc4Curve(CURVE_POINTS)
            if (curveFloats.size != CURVE_POINTS * 2) {
                throw IllegalStateException("Expected ${CURVE_POINTS * 2} floats from logc4Curve, got ${curveFloats.size}")
            }
            val yAt0 = curveFloats[1]
            val yAt1 = curveFloats[curveFloats.size - 1]
            sb.appendLine("- Camera ID: `${cam.cameraId}` | `TONEMAP_MAX_CURVE_POINTS`=`$maxPts`")
            sb.appendLine("- Rust 64-point LogC4 curve (direct clamped outputs, not endpoint-rescaled): `x=0.0 -> y=${Camera2Helpers.fmt(yAt0, 6)}` (expected ~0.092864), `x=1.0 -> y=${Camera2Helpers.fmt(yAt1, 6)}` (expected ~0.4275)")

            val tonemapCurve = TonemapCurve(curveFloats, curveFloats, curveFloats)
            val chars = manager.getCameraCharacteristics(cam.cameraId)
            val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toSet() ?: emptySet()
            val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet() ?: emptySet()

            val chosenSize = cam.yuvSizes.firstOrNull { it.first == 1920 && it.second == 1080 }
                ?: cam.yuvSizes.firstOrNull { it.first <= 1920 && it.second <= 1080 }
                ?: cam.yuvSizes.firstOrNull()
                ?: (1280 to 720)

            reader = ImageReader.newInstance(chosenSize.first, chosenSize.second, ImageFormat.YUV_420_888, 4)
            device = Camera2Helpers.openCameraSuspend(manager, cam.cameraId, handler)
            session = Camera2Helpers.createSessionSuspend(device, listOf(OutputConfiguration(reader.surface)), executor)
            timingHandle = NativeBridge.createTiming()

            val latch = CountDownLatch(1)
            val stop = AtomicBoolean(false)
            var frameCount = 0
            var startSensorTs = -1L
            var resultCount = 0
            var captureFailures = 0
            var modeHonoredCount = 0
            var modeOverriddenCount = 0
            var modeMissingCount = 0
            val observedModes = LinkedHashSet<String>()
            val observedEdge = LinkedHashSet<String>()
            val observedNr = LinkedHashSet<String>()

            var curveCheckedCount = 0
            var curveMissingCount = 0
            var curvePointCountMismatch = 0
            var maxAbsCurveError = 0f
            var lastReturnedPointsDesc = "none"

            reader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (stop.get()) return@setOnImageAvailableListener
                    frameCount += 1
                    val ts = img.timestamp
                    if (startSensorTs < 0L) startSensorTs = ts
                    if (timingHandle != 0L) NativeBridge.pushTimestamp(timingHandle, ts)
                    if (ts - startSensorTs >= CAPTURE_DURATION_NS) {
                        stop.set(true)
                        latch.countDown()
                    }
                } finally {
                    runCatching { img.close() }
                }
            }, handler)

            val cb = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    req: CaptureRequest,
                    res: TotalCaptureResult
                ) {
                    if (stop.get()) return
                    resultCount += 1
                    val mode = res.get(CaptureResult.TONEMAP_MODE)
                    observedModes.add(Camera2Helpers.tonemapModeName(mode))
                    when (mode) {
                        CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE -> modeHonoredCount += 1
                        null -> modeMissingCount += 1
                        else -> modeOverriddenCount += 1
                    }
                    observedEdge.add(Camera2Helpers.edgeModeName(res.get(CaptureResult.EDGE_MODE)))
                    observedNr.add(Camera2Helpers.nrModeName(res.get(CaptureResult.NOISE_REDUCTION_MODE)))

                    val retCurve = res.get(CaptureResult.TONEMAP_CURVE)
                    if (retCurve == null) {
                        curveMissingCount += 1
                    } else {
                        curveCheckedCount += 1
                        val rCnt = retCurve.getPointCount(TonemapCurve.CHANNEL_RED)
                        val gCnt = retCurve.getPointCount(TonemapCurve.CHANNEL_GREEN)
                        val bCnt = retCurve.getPointCount(TonemapCurve.CHANNEL_BLUE)
                        lastReturnedPointsDesc = "R=$rCnt, G=$gCnt, B=$bCnt"
                        if (rCnt != CURVE_POINTS || gCnt != CURVE_POINTS || bCnt != CURVE_POINTS) {
                            curvePointCountMismatch += 1
                        } else {
                            for (ch in intArrayOf(
                                TonemapCurve.CHANNEL_RED,
                                TonemapCurve.CHANNEL_GREEN,
                                TonemapCurve.CHANNEL_BLUE
                            )) {
                                for (i in 0 until CURVE_POINTS) {
                                    val pt = retCurve.getPoint(ch, i)
                                    val ex = abs(pt.x - curveFloats[i * 2])
                                    val ey = abs(pt.y - curveFloats[i * 2 + 1])
                                    if (ex > maxAbsCurveError) maxAbsCurveError = ex
                                    if (ey > maxAbsCurveError) maxAbsCurveError = ey
                                }
                            }
                        }
                    }
                }

                override fun onCaptureFailed(
                    s: CameraCaptureSession,
                    req: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    captureFailures += 1
                }
            }

            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(reader.surface)
                set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                set(CaptureRequest.TONEMAP_CURVE, tonemapCurve)
                if (edgeModes.contains(CameraMetadata.EDGE_MODE_OFF)) {
                    set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                }
                if (nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF)) {
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                }
            }.build()

            session.setRepeatingRequest(req, cb, handler)
            val reached5s = latch.await(WALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            stop.set(true)
            runCatching { session.stopRepeating() }

            val drain = CountDownLatch(1)
            handler.post { drain.countDown() }
            drain.await(1000L, TimeUnit.MILLISECONDS)

            var durationSec = 0.0
            var avgFps = 0.0
            var invalidDeltas = 0
            if (timingHandle != 0L) {
                val stats = NativeBridge.timingSummary(timingHandle)
                durationSec = stats[1]
                avgFps = stats[2]
                invalidDeltas = stats[12].toInt()
            }

            sb.appendLine("- Output: `YUV_420_888` `${chosenSize.first}x${chosenSize.second}`, frames=`$frameCount`, results=`$resultCount`, failures=`$captureFailures`, duration=`${Camera2Helpers.fmt(durationSec, 3)} s`, avg=`${Camera2Helpers.fmt(avgFps, 2)} fps`, invalidDeltas=`$invalidDeltas`, reached5s=`$reached5s`")
            sb.appendLine("- `CaptureResult.TONEMAP_MODE`: observed=`[${observedModes.joinToString(", ")}]`, honored=`$modeHonoredCount`, overridden=`$modeOverriddenCount`, missing=`$modeMissingCount`")
            sb.appendLine("- `CaptureResult.TONEMAP_CURVE`: echoed=`$curveCheckedCount`, missing=`$curveMissingCount`, pointCounts=`($lastReturnedPointsDesc)`, countMismatches=`$curvePointCountMismatch`, maxAbsError=`${Camera2Helpers.fmt(maxAbsCurveError, 6)}` (tolerance=`$CURVE_TOLERANCE`)")
            sb.appendLine("- Returned `EDGE_MODE`: `[${observedEdge.joinToString(", ")}]` | `NOISE_REDUCTION_MODE`: `[${observedNr.joinToString(", ")}]`")

            val badge = when {
                frameCount == 0 || resultCount == 0 -> BadgeStatus.FAIL
                modeOverriddenCount > 0 -> BadgeStatus.FAIL
                curvePointCountMismatch > 0 -> BadgeStatus.FAIL
                curveCheckedCount > 0 && maxAbsCurveError > CURVE_TOLERANCE -> BadgeStatus.FAIL
                invalidDeltas > 0 || durationSec < 4.5 || modeMissingCount == resultCount || curveCheckedCount == 0 ->
                    BadgeStatus.WARN
                else -> BadgeStatus.PASS
            }
            sb.appendLine("- 3B Badge: `${badge.displayLabel}`")
            log("Suite 3B complete: ${badge.displayLabel} (honored=$modeHonoredCount/$resultCount, maxErr=${Camera2Helpers.fmt(maxAbsCurveError, 5)})")
            return badge to sb.toString().trimEnd()
        } catch (t: Throwable) {
            sb.appendLine("- **FAIL:** Custom tonemap curve capture failed: `${t::class.java.simpleName}: ${t.message}`")
            log("Suite 3B error: ${t::class.java.simpleName}: ${t.message}")
            return BadgeStatus.FAIL to sb.toString().trimEnd()
        } finally {
            if (timingHandle != 0L) runCatching { NativeBridge.destroyTiming(timingHandle) }
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching {
                thread.quitSafely()
                thread.join(1000L)
            }
        }
    }
}
