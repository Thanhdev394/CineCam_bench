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
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import kotlinx.coroutines.delay
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object Suite2RawCapture {

    private const val TARGET_WIDTH = 4096
    private const val TARGET_HEIGHT = 3072
    private const val TARGET_FRAME_DURATION_NS = 41_666_667L // rounded integer approximation to 24.000 fps
    private const val TARGET_EXPOSURE_NS = 20_833_333L // 1/48 s
    private const val TARGET_CAPTURE_NS = 8_000_000_000L // 8 seconds elapsed sensor time
    private const val WARMUP_FRAMES = 5
    private const val AUDIT_FRAME_ONE_BASED = 30
    private const val WALL_TIMEOUT_MS = 16_000L

    private data class CameraRunSummary(
        val cameraId: String,
        val markdown: String,
        val raw24fpsBadge: BadgeStatus,
        val bitDepthBadge: BadgeStatus,
        val timingHandle: Long,
        val rawAudit: DoubleArray
    )

    suspend fun run(
        context: Context,
        suite1: Suite1Output,
        hasCameraPermission: Boolean,
        log: (String) -> Unit
    ): Suite2Output {
        val sb = StringBuilder()
        sb.appendLine("> Target: Single `RAW_SENSOR` `4096x3072` stream for 8.0s elapsed sensor time at locked 24.000 fps (`SENSOR_FRAME_DURATION = 41,666,667 ns`, an integer approximation to 24 fps; `SENSOR_EXPOSURE_TIME = 20,833,333 ns`). Frame #30 (one-based) audited zero-copy in Rust while Image remains open. Observed max-code bit depth is only a lower bound under observed exposure, not proof of native ADC depth.")
        sb.appendLine()

        if (!hasCameraPermission) {
            sb.appendLine("- **SKIPPED (WARN):** `CAMERA` permission was not granted.")
            return Suite2Output(
                markdown = sb.toString().trimEnd(),
                raw24fpsBadge = BadgeStatus.WARN,
                bitDepthBadge = BadgeStatus.WARN,
                timingHandle = 0L,
                rawAudit = DoubleArray(0),
                testedCameraId = suite1.primaryCameraId
            )
        }

        if (!NativeBridge.isLoaded) {
            sb.appendLine("- **FAIL:** Native library `libcinemacam_core.so` failed to load: `${NativeBridge.loadError}`")
            return Suite2Output(
                markdown = sb.toString().trimEnd(),
                raw24fpsBadge = BadgeStatus.FAIL,
                bitDepthBadge = BadgeStatus.FAIL,
                timingHandle = 0L,
                rawAudit = DoubleArray(0),
                testedCameraId = suite1.primaryCameraId
            )
        }

        val candidates = suite1.backCameras.filter { it.hasRaw4096x3072 }
        val nonCandidates = suite1.backCameras.filter { !it.hasRaw4096x3072 }

        if (nonCandidates.isNotEmpty()) {
            sb.appendLine("### Back Cameras Without `RAW_SENSOR 4096x3072`")
            for (c in nonCandidates) {
                val rawList = if (c.rawSizes.isEmpty()) "none" else c.rawSizes.joinToString(", ") { "${it.first}x${it.second}" }
                sb.appendLine("- Camera `${c.cameraId}` (physicalOnly=${c.isPhysicalOnly}): RAW capability=${c.supportsRaw}, advertised RAW_SENSOR sizes=[$rawList] — not substituted for 4096x3072.")
            }
            sb.appendLine()
        }

        if (candidates.isEmpty()) {
            log("Suite 2: No back camera advertises RAW_SENSOR 4096x3072 (WARN)")
            sb.appendLine("### Primary Open Gate RAW Test Result")
            sb.appendLine("- **WARN:** No back-facing camera advertises `RAW_SENSOR` at `4096x3072`. Refusing to silently choose a different resolution or mark a fallback as PASS.")
            return Suite2Output(
                markdown = sb.toString().trimEnd(),
                raw24fpsBadge = BadgeStatus.WARN,
                bitDepthBadge = BadgeStatus.WARN,
                timingHandle = 0L,
                rawAudit = DoubleArray(0),
                testedCameraId = suite1.primaryCameraId
            )
        }

        // Test every back-facing camera advertising RAW_SENSOR 4096x3072 (logical/top-level first).
        val ordered = candidates.sortedBy { it.isPhysicalOnly }
        var primaryRun: CameraRunSummary? = null

        for (cam in ordered) {
            log("Suite 2: Running 8s 4096x3072 RAW_SENSOR capture on back camera ${cam.cameraId}...")
            val runResult = runSingleCamera(context, cam.cameraId, log)
            sb.appendLine(runResult.markdown)
            sb.appendLine()
            if (primaryRun == null) {
                primaryRun = runResult
            } else {
                // Keep the best valid run if the first candidate failed to open (e.g. physical-only),
                // otherwise destroy extra timing handles to avoid leaking native memory.
                if (primaryRun.raw24fpsBadge != BadgeStatus.PASS && runResult.raw24fpsBadge == BadgeStatus.PASS) {
                    if (primaryRun.timingHandle != 0L) {
                        runCatching { NativeBridge.destroyTiming(primaryRun!!.timingHandle) }
                    }
                    primaryRun = runResult
                } else if (runResult.timingHandle != 0L) {
                    runCatching { NativeBridge.destroyTiming(runResult.timingHandle) }
                }
            }
            // Brief cooldown between multiple rear sensors if present
            if (ordered.size > 1) delay(300L)
        }

        val chosen = primaryRun!!
        return Suite2Output(
            markdown = sb.toString().trimEnd(),
            raw24fpsBadge = chosen.raw24fpsBadge,
            bitDepthBadge = chosen.bitDepthBadge,
            timingHandle = chosen.timingHandle,
            rawAudit = chosen.rawAudit,
            testedCameraId = chosen.cameraId
        )
    }

    private suspend fun runSingleCamera(
        context: Context,
        cameraId: String,
        log: (String) -> Unit
    ): CameraRunSummary {
        val sb = StringBuilder()
        sb.appendLine("### Camera ID `$cameraId` — `RAW_SENSOR` `4096x3072` @ 24.000 fps (8s)")

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val thread = HandlerThread("Suite2Raw-$cameraId").apply { start() }
        val handler = Handler(thread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }

        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null
        var timingHandle = 0L

        try {
            val chars = manager.getCameraCharacteristics(cameraId)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
            val hasManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val maxFrameDur = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()
            val hasLocked24Range = fpsRanges.any { it.lower == 24 && it.upper == 24 }
            val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toSet() ?: emptySet()
            val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet() ?: emptySet()
            val staticWhiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
            val staticBlackPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p ->
                IntArray(4).also { p.copyTo(it, 0) }
            }

            val reqExposure = if (expRange != null) {
                TARGET_EXPOSURE_NS.coerceIn(expRange.lower, expRange.upper)
            } else {
                TARGET_EXPOSURE_NS
            }
            val reqIso = if (isoRange != null) {
                400.coerceIn(isoRange.lower, isoRange.upper)
            } else {
                400
            }
            val reqFrameDur = if (maxFrameDur != null && maxFrameDur > 0L) {
                TARGET_FRAME_DURATION_NS.coerceAtMost(maxFrameDur)
            } else {
                TARGET_FRAME_DURATION_NS
            }

            sb.appendLine("- Advertised `MANUAL_SENSOR`: `$hasManualSensor` | Advertised `[24, 24]` AE FPS range: `$hasLocked24Range` (all: ${fpsRanges.joinToString(", ") { "[${it.lower},${it.upper}]" }})")
            sb.appendLine("- Exposure limit: `${expRange?.lower ?: "unknown"}..${expRange?.upper ?: "unknown"} ns` (requested `${reqExposure} ns`, target `${TARGET_EXPOSURE_NS} ns`)")
            sb.appendLine("- Max frame duration: `${maxFrameDur ?: "unknown"} ns` (requested `${reqFrameDur} ns`, target `${TARGET_FRAME_DURATION_NS} ns`)")
            sb.appendLine("- Static black level: `${staticBlackPattern?.joinToString(", ", "[", "]") ?: "unknown"}` | Static white level: `${staticWhiteLevel ?: "unknown"}`")

            timingHandle = NativeBridge.createTiming()
            if (timingHandle == 0L) {
                throw IllegalStateException("NativeBridge.createTiming() returned 0")
            }

            imageReader = ImageReader.newInstance(TARGET_WIDTH, TARGET_HEIGHT, ImageFormat.RAW_SENSOR, 6)
            cameraDevice = Camera2Helpers.openCameraSuspend(manager, cameraId, handler)
            val outConfig = OutputConfiguration(imageReader.surface)
            captureSession = Camera2Helpers.createSessionSuspend(cameraDevice, listOf(outConfig), executor)

            val doneLatch = CountDownLatch(1)
            val stopRequested = AtomicBoolean(false)

            // State accessed exclusively on `handler`'s single thread!
            var totalImages = 0
            var steadyFrames = 0
            var steadyStartSensorTs = -1L
            var lastSensorTs = -1L
            var actualWidth = 0
            var actualHeight = 0
            var actualFormat = 0
            var rawAuditResult = DoubleArray(0)
            var rawAuditDetails = "Frame #$AUDIT_FRAME_ONE_BASED not reached"
            var rawAuditAttempted = false
            var rawAuditFailedReason: String? = null

            val imageTimestamps = LinkedHashSet<Long>()
            val resultTimestamps = LinkedHashSet<Long>()
            var captureFailures = 0
            var resultCount = 0
            var missingExposureResults = 0
            var missingFrameDurResults = 0
            var minActualExp = Long.MAX_VALUE
            var maxActualExp = Long.MIN_VALUE
            var minActualDur = Long.MAX_VALUE
            var maxActualDur = Long.MIN_VALUE
            val observedEdgeModes = LinkedHashSet<String>()
            val observedNrModes = LinkedHashSet<String>()
            var sampleDynBlack: String? = null
            var sampleDynWhite: String? = null
            var sampleWbGains: String? = null
            var sampleNeutralPoint: String? = null
            var frame30Condition = "unknown"

            imageReader.setOnImageAvailableListener({ reader ->
                val img = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (stopRequested.get()) return@setOnImageAvailableListener
                    totalImages += 1
                    actualWidth = img.width
                    actualHeight = img.height
                    actualFormat = img.format
                    val ts = img.timestamp
                    imageTimestamps.add(ts)
                    lastSensorTs = ts

                    if (totalImages == AUDIT_FRAME_ONE_BASED) {
                        rawAuditAttempted = true
                        try {
                            val planes = img.planes
                            val nativeLe = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
                            if (img.format != ImageFormat.RAW_SENSOR) {
                                rawAuditFailedReason = "Unexpected image format ${img.format} (expected RAW_SENSOR=32)"
                            } else if (planes.isEmpty()) {
                                rawAuditFailedReason = "Image has 0 planes"
                            } else if (!nativeLe) {
                                rawAuditFailedReason = "Device native endianness is not little-endian"
                            } else {
                                val plane = planes[0]
                                val buf = plane.buffer
                                if (plane.pixelStride != 2) {
                                    rawAuditFailedReason = "Unexpected RAW16 pixelStride=${plane.pixelStride} (expected 2)"
                                } else if (!buf.isDirect) {
                                    rawAuditFailedReason = "RAW16 plane ByteBuffer is not direct"
                                } else {
                                    val pos = buf.position()
                                    val rem = buf.remaining()
                                    val rowStride = plane.rowStride
                                    val audit = NativeBridge.auditRaw16(
                                        buf,
                                        pos,
                                        rem,
                                        img.width,
                                        img.height,
                                        rowStride
                                    )
                                    rawAuditResult = audit
                                    rawAuditDetails = "Frame #$AUDIT_FRAME_ONE_BASED audited zero-copy (pos=$pos, len=$rem, ${img.width}x${img.height}, rowStride=$rowStride, pixelStride=${plane.pixelStride}, nativeLE=$nativeLe): " +
                                        "min=${audit[0].toInt()}, max=${audit[1].toInt()}, p50=${audit[2].toInt()}, p99=${audit[3].toInt()}, " +
                                        "nonZeroRatio=${Camera2Helpers.fmt(audit[4], 5)}, inferredLowerBoundDepth=${audit[5].toInt()}-bit"
                                    log("Suite 2: $rawAuditDetails")
                                }
                            }
                        } catch (t: Throwable) {
                            rawAuditFailedReason = "${t::class.java.simpleName}: ${t.message}"
                            rawAuditDetails = "Frame #$AUDIT_FRAME_ONE_BASED audit threw: $rawAuditFailedReason"
                        }
                    }

                    if (totalImages > WARMUP_FRAMES) {
                        if (steadyStartSensorTs < 0L) {
                            steadyStartSensorTs = ts
                        }
                        steadyFrames += 1
                        NativeBridge.pushTimestamp(timingHandle, ts)
                        val elapsedSensorNs = ts - steadyStartSensorTs
                        if (elapsedSensorNs >= TARGET_CAPTURE_NS) {
                            stopRequested.set(true)
                            doneLatch.countDown()
                        }
                    }
                } catch (t: Throwable) {
                    log("Suite 2 image listener error: ${t.message}")
                } finally {
                    runCatching { img.close() }
                }
            }, handler)

            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (stopRequested.get()) return
                    resultCount += 1
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                    if (ts != null) {
                        resultTimestamps.add(ts)
                    }
                    val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    if (exp != null) {
                        if (exp < minActualExp) minActualExp = exp
                        if (exp > maxActualExp) maxActualExp = exp
                    } else {
                        missingExposureResults += 1
                    }
                    val dur = result.get(CaptureResult.SENSOR_FRAME_DURATION)
                    if (dur != null) {
                        if (dur < minActualDur) minActualDur = dur
                        if (dur > maxActualDur) maxActualDur = dur
                    } else {
                        missingFrameDurResults += 1
                    }
                    observedEdgeModes.add(Camera2Helpers.edgeModeName(result.get(CaptureResult.EDGE_MODE)))
                    observedNrModes.add(Camera2Helpers.nrModeName(result.get(CaptureResult.NOISE_REDUCTION_MODE)))

                    if (sampleDynBlack == null) {
                        result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.let { dbl ->
                            sampleDynBlack = dbl.joinToString(", ", "[", "]") { Camera2Helpers.fmt(it, 2) }
                        }
                    }
                    if (sampleDynWhite == null) {
                        result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)?.let { dwl ->
                            sampleDynWhite = dwl.toString()
                        }
                    }
                    if (sampleWbGains == null) {
                        result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
                            sampleWbGains = "[R=${Camera2Helpers.fmt(g.red, 3)}, Ge=${Camera2Helpers.fmt(g.greenEven, 3)}, Go=${Camera2Helpers.fmt(g.greenOdd, 3)}, B=${Camera2Helpers.fmt(g.blue, 3)}]"
                        }
                    }
                    if (sampleNeutralPoint == null) {
                        result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { np ->
                            sampleNeutralPoint = np.joinToString(", ", "[", "]") { "${it.numerator}/${it.denominator}" }
                        }
                    }
                    if (resultCount == AUDIT_FRAME_ONE_BASED) {
                        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                        frame30Condition = "exposure=${exp ?: "unknown"} ns, frameDuration=${dur ?: "unknown"} ns, ISO=${iso ?: "unknown"}"
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    captureFailures += 1
                }
            }

            val reqBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL).apply {
                addTarget(imageReader.surface)
                if (hasManualSensor) {
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, reqExposure)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, reqFrameDur)
                    set(CaptureRequest.SENSOR_SENSITIVITY, reqIso)
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    if (hasLocked24Range) {
                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(24, 24))
                    }
                }
                if (edgeModes.contains(CameraMetadata.EDGE_MODE_OFF)) {
                    set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                }
                if (nrModes.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF)) {
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                }
            }

            captureSession.setRepeatingRequest(reqBuilder.build(), captureCallback, handler)
            val completedBySensorTime = doneLatch.await(WALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            stopRequested.set(true)

            runCatching { captureSession.stopRepeating() }
            runCatching { captureSession.abortCaptures() }

            // Wait briefly for handler queue to drain any in-flight callbacks before summarizing
            val drainLatch = CountDownLatch(1)
            handler.post { drainLatch.countDown() }
            drainLatch.await(1000L, TimeUnit.MILLISECONDS)

            val summary = NativeBridge.timingSummary(timingHandle)
            val frameCount = summary[0].toInt()
            val durationSec = summary[1]
            val avgFps = summary[2]
            val first3sFps = summary[3]
            val last3sFps = summary[4]
            val minMs = summary[5]
            val p50Ms = summary[6]
            val p95Ms = summary[7]
            val p99Ms = summary[8]
            val maxMs = summary[9]
            val dropped = summary[10].toInt()
            val throttled = summary[11] > 0.5
            val invalidDeltas = summary[12].toInt()

            val matchedTs = imageTimestamps.intersect(resultTimestamps).size
            val unmatchedImages = imageTimestamps.size - matchedTs
            val unmatchedResults = resultTimestamps.size - matchedTs

            sb.appendLine("- Actual output: `${actualWidth}x${actualHeight}`, format=`$actualFormat` (RAW_SENSOR=32), total acquired images=`$totalImages` (warm-up excluded=`$WARMUP_FRAMES`, steady-state samples=`$frameCount`, stoppedBySensorClock=`$completedBySensorTime`)")
            sb.appendLine("- Timing (sensor timestamps via Rust `FrameTimingCollector`): duration=`${Camera2Helpers.fmt(durationSec, 3)} s`, avg=`${Camera2Helpers.fmt(avgFps, 3)} fps`, first3s=`${Camera2Helpers.fmt(first3sFps, 3)} fps`, last3s=`${Camera2Helpers.fmt(last3sFps, 3)} fps`, delta ms min/p50/p95/p99/max=`${Camera2Helpers.fmt(minMs, 2)} / ${Camera2Helpers.fmt(p50Ms, 2)} / ${Camera2Helpers.fmt(p95Ms, 2)} / ${Camera2Helpers.fmt(p99Ms, 2)} / ${Camera2Helpers.fmt(maxMs, 2)}`, intervals >45ms=`$dropped`, throttled=`$throttled`, invalidDeltas=`$invalidDeltas`")
            sb.appendLine("- CaptureResult telemetry: results=`$resultCount`, matchedImageResults=`$matchedTs` (unmatchedImages=`$unmatchedImages`, unmatchedResults=`$unmatchedResults`), captureFailures=`$captureFailures`")
            sb.appendLine("- Actual `SENSOR_EXPOSURE_TIME`: `${if (minActualExp <= maxActualExp) "$minActualExp..$maxActualExp ns" else "missing"}` (missing in $missingExposureResults results)")
            sb.appendLine("- Actual `SENSOR_FRAME_DURATION`: `${if (minActualDur <= maxActualDur) "$minActualDur..$maxActualDur ns" else "missing"}` (missing in $missingFrameDurResults results)")
            sb.appendLine("- Actual `EDGE_MODE`: `[${observedEdgeModes.joinToString(", ")}]` | `NOISE_REDUCTION_MODE`: `[${observedNrModes.joinToString(", ")}]`")
            sb.appendLine("- Dynamic black level: `${sampleDynBlack ?: "unknown"}` | Dynamic white level: `${sampleDynWhite ?: "unknown"}` | WB gains: `${sampleWbGains ?: "unknown"}` | Neutral color point: `${sampleNeutralPoint ?: "unknown"}`")
            sb.appendLine("- Frame #$AUDIT_FRAME_ONE_BASED RAW16 zero-copy audit: $rawAuditDetails (scene/exposure: $frame30Condition)")
            if (rawAuditFailedReason != null) {
                sb.appendLine("- Frame #$AUDIT_FRAME_ONE_BASED audit error: `$rawAuditFailedReason`")
            }

            // Assign badges strictly from real evidence (never fabricate PASS)
            val raw24Badge = when {
                actualWidth != TARGET_WIDTH || actualHeight != TARGET_HEIGHT || actualFormat != ImageFormat.RAW_SENSOR ->
                    BadgeStatus.FAIL
                invalidDeltas > 0 ->
                    BadgeStatus.WARN
                durationSec < 7.5 || frameCount < 160 ->
                    if (frameCount == 0) BadgeStatus.FAIL else BadgeStatus.WARN
                throttled || avgFps < 22.0 ->
                    BadgeStatus.FAIL
                avgFps in 23.5..24.5 && p95Ms < 45.0 && dropped <= 2 && captureFailures == 0 ->
                    BadgeStatus.PASS
                else ->
                    BadgeStatus.WARN
            }

            val bitDepthBadge = when {
                rawAuditResult.size == 6 -> {
                    val inferredBits = rawAuditResult[5].toInt()
                    val nonZero = rawAuditResult[4]
                    when {
                        nonZero <= 0.0 -> BadgeStatus.FAIL
                        inferredBits >= 12 -> BadgeStatus.PASS
                        else -> BadgeStatus.WARN // <=10-bit max code could be underexposed 12-bit or native 10-bit ADC
                    }
                }
                rawAuditAttempted && rawAuditFailedReason != null -> BadgeStatus.FAIL
                else -> BadgeStatus.WARN
            }

            sb.appendLine("- Suite 2 Badges for camera `$cameraId`: RAW 24fps=`${raw24Badge.displayLabel}`, Sensor Bit Depth lower-bound=`${bitDepthBadge.displayLabel}`")
            log("Suite 2 camera $cameraId complete: avg=${Camera2Helpers.fmt(avgFps, 2)} fps, badges=${raw24Badge.displayLabel}/${bitDepthBadge.displayLabel}")

            return CameraRunSummary(
                cameraId = cameraId,
                markdown = sb.toString().trimEnd(),
                raw24fpsBadge = raw24Badge,
                bitDepthBadge = bitDepthBadge,
                timingHandle = timingHandle,
                rawAudit = rawAuditResult
            )
        } catch (t: Throwable) {
            sb.appendLine("- **FAIL:** Capture exception on camera `$cameraId`: `${t::class.java.simpleName}: ${t.message}`")
            log("Suite 2 camera $cameraId error: ${t::class.java.simpleName}: ${t.message}")
            if (timingHandle != 0L) {
                runCatching { NativeBridge.destroyTiming(timingHandle) }
                timingHandle = 0L
            }
            return CameraRunSummary(
                cameraId = cameraId,
                markdown = sb.toString().trimEnd(),
                raw24fpsBadge = BadgeStatus.FAIL,
                bitDepthBadge = BadgeStatus.WARN,
                timingHandle = 0L,
                rawAudit = DoubleArray(0)
            )
        } finally {
            runCatching { captureSession?.close() }
            runCatching { cameraDevice?.close() }
            runCatching { imageReader?.close() }
            runCatching {
                thread.quitSafely()
                thread.join(1000L)
            }
        }
    }
}
