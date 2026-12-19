package com.cinemacam.benchmark

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.BatteryManager
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil

object Suite4GpuHevcBench {

    private const val PRIMARY_WIDTH = 3088
    private const val PRIMARY_HEIGHT = 2160
    private const val PRIMARY_FRAMES = 192 // 8.0s @ 24.000 fps
    private const val ALT_FRAMES = 48 // 2.0s @ 24.000 fps for 4C alternatives
    private const val TARGET_FPS = 24
    private const val TARGET_BITRATE = 120_000_000
    private const val GPU_BUDGET_MS = 41.67
    private const val COLOR_FORMAT_YUV_P010 = 0x00000036 // 54
    private const val IMAGE_FORMAT_YCBCR_P010 = 54

    private data class GpuTimingMetrics(
        val sampleCount: Int,
        val p50Ms: Double,
        val p95Ms: Double,
        val maxMs: Double,
        val avgMs: Double
    )

    private data class EncodeProbeOutcome(
        val label: String,
        val attempted: Boolean,
        val supported: Boolean,
        val encodedFrames: Int,
        val totalOutputBytes: Long,
        val wallElapsedMs: Double,
        val gpuMetrics: GpuTimingMetrics?,
        val outputFormatStr: String,
        val outputProfileCode: Int?,
        val bitstreamGeneralProfileIdc: Int?,
        val effectiveBitrate: Int,
        val rateControlMode: String,
        val verifiedMain10: Boolean,
        val error: String?,
        val notes: List<String>
    )

    fun run(context: Context, suite1: Suite1Output, log: (String) -> Unit): Suite4Output {
        val sb = StringBuilder()
        sb.appendLine("> Synthetic input: reproducible `4096x3072` unsigned 16-bit RGGB Bayer `GL_R16UI` texture (`seed=0xC14ECA40`, black=`64`, white=`4095`, neutral D50 forward matrix explicitly transposed to column-major, 17x13 RGBA16F lens shading, gentle -0.25..+0.25 stop sweep across 192 frames). GPU timing method: GLES 3.1 `glFenceSync` + `glClientWaitSync` + monotonic `Instant` clock measuring completed GPU work per frame before `eglSwapBuffers` (distinguished separately from end-to-end encode throughput). Color transfer: ARRI LogC4 is recorded out-of-band (Android has no standard LogC4 transfer tag; never mislabeled as HLG).")
        sb.appendLine()

        val tempBefore = readBatteryTempTenthsC(context)
        sb.appendLine("- Battery temperature (start): ${formatTempTenths(tempBefore)}")

        if (!NativeBridge.isLoaded) {
            sb.appendLine("- **FAIL:** Native library `libcinemacam_core.so` unavailable: `${NativeBridge.loadError}`")
            return Suite4Output(
                markdown = sb.toString().trimEnd(),
                gpuBudgetBadge = BadgeStatus.FAIL,
                hevc10BitBadge = BadgeStatus.FAIL
            )
        }

        val hwMain10Encoder = suite1.hevcEncoders.firstOrNull { it.isHardware && it.supportsMain10 }
        val hwAnyEncoder = hwMain10Encoder ?: suite1.hevcEncoders.firstOrNull { it.isHardware }

        sb.appendLine("- Selected hardware `video/hevc` encoder: `${hwAnyEncoder?.name ?: "none"}` (Main10 advertised=`${hwMain10Encoder != null}`, Surface=`${hwAnyEncoder?.supportsSurface ?: false}`, P010=`${hwAnyEncoder?.supportsP010 ?: false}`)")
        sb.appendLine()

        // Single dedicated owner thread for all EGL/GLES calls (strictly thread-affine per SPEC).
        val eglExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "CineCamEglOwner").apply { isDaemon = true }
        }

        var outcome4A: EncodeProbeOutcome? = null
        var outcome4B: EncodeProbeOutcome? = null
        var offscreenGpuOnlyMetrics: GpuTimingMetrics? = null
        var offscreenCopyMsAvg: Double? = null
        var offscreenError: String? = null

        try {
            // --- 4A: 3088x2160 Main10 via 10-bit R10G10B10A2 EGL Surface ---
            log("Suite 4A: Running 3088x2160 Main10 10-bit EGL Surface path (192 frames)...")
            outcome4A = if (hwMain10Encoder == null || !hwMain10Encoder.supportsSurface) {
                EncodeProbeOutcome(
                    label = "4A Surface 3088x2160 Main10",
                    attempted = false,
                    supported = false,
                    encodedFrames = 0,
                    totalOutputBytes = 0L,
                    wallElapsedMs = 0.0,
                    gpuMetrics = null,
                    outputFormatStr = "n/a",
                    outputProfileCode = null,
                    bitstreamGeneralProfileIdc = null,
                    effectiveBitrate = 0,
                    rateControlMode = "n/a",
                    verifiedMain10 = false,
                    error = "No hardware video/hevc encoder advertising HEVCProfileMain10 + COLOR_FormatSurface",
                    notes = emptyList()
                )
            } else {
                runSurfaceMain10Path(
                    eglExecutor = eglExecutor,
                    codecName = hwMain10Encoder.name,
                    width = PRIMARY_WIDTH,
                    height = PRIMARY_HEIGHT,
                    frameCount = PRIMARY_FRAMES,
                    label = "4A Surface 3088x2160 Main10",
                    log = log
                )
            }
            appendOutcome(sb, "### 4A: Primary `3088x2160` 10-bit EGL Surface (`R10G10B10A2`) + Hardware HEVC Main10", outcome4A)
            sb.appendLine()

            // --- 4B: 3088x2160 Main10 via Pass 3 Tight P010 SSBO + Known-Layout ByteBuffer ---
            log("Suite 4B: Running 3088x2160 Pass 1+2+3 P010 SSBO path (192 frames)...")
            val res4B = runP010Path(
                eglExecutor = eglExecutor,
                encoderInfo = hwMain10Encoder,
                width = PRIMARY_WIDTH,
                height = PRIMARY_HEIGHT,
                frameCount = PRIMARY_FRAMES,
                log = log
            )
            outcome4B = res4B.encodeOutcome
            offscreenGpuOnlyMetrics = res4B.offscreenGpuMetrics
            offscreenCopyMsAvg = res4B.avgCopyP010Ms
            offscreenError = res4B.offscreenError

            sb.appendLine("### 4B: Primary `3088x2160` Pass 3 Tight P010 SSBO + Hardware HEVC Main10 (`COLOR_FormatYUVP010`)")
            sb.appendLine("- Note: GLES SSBO is NOT automatically a MediaCodec input buffer (non-zero-copy readback via `glMapBufferRange` + row repacking). Pass 3 packs BT.2020 full-range 10-bit P010 (bits 15:6); LogC4 transfer is recorded out-of-band.")
            if (offscreenGpuOnlyMetrics != null) {
                sb.appendLine("- Rust GPU Pass 1+2+3 offscreen completion (glFenceSync + Instant, n=${offscreenGpuOnlyMetrics.sampleCount}): p50=`${Camera2Helpers.fmt(offscreenGpuOnlyMetrics.p50Ms, 2)} ms`, p95=`${Camera2Helpers.fmt(offscreenGpuOnlyMetrics.p95Ms, 2)} ms`, max=`${Camera2Helpers.fmt(offscreenGpuOnlyMetrics.maxMs, 2)} ms`, avg=`${Camera2Helpers.fmt(offscreenGpuOnlyMetrics.avgMs, 2)} ms` | CPU `copyP010` readback avg=`${Camera2Helpers.fmt(offscreenCopyMsAvg ?: 0.0, 2)} ms`")
            }
            if (offscreenError != null) {
                sb.appendLine("- Offscreen P010 GPU runner error: `$offscreenError`")
            }
            if (outcome4B != null) {
                appendOutcomeBody(sb, outcome4B)
            }
            sb.appendLine()

            // --- 4C: Alignment Alternatives (3072x2144, 3840x2160) & 8-bit Path ---
            sb.appendLine("### 4C: Alignment Alternatives & 8-bit Encoder Path (Reported Separately; Never Promoted to 3088x2160 Main10 Badge)")
            if (hwMain10Encoder != null && hwMain10Encoder.supportsSurface) {
                log("Suite 4C: Probing 3072x2144 Main10 Surface ($ALT_FRAMES frames)...")
                val alt3072 = runSurfaceMain10Path(
                    eglExecutor = eglExecutor,
                    codecName = hwMain10Encoder.name,
                    width = 3072,
                    height = 2144,
                    frameCount = ALT_FRAMES,
                    label = "4C-1 3072x2144 Main10 Surface",
                    log = log
                )
                appendOutcome(sb, "#### 4C-1: `3072x2144` @ 24 fps Main10 (16-aligned alternative, $ALT_FRAMES frames)", alt3072)

                log("Suite 4C: Probing 3840x2160 Main10 Surface ($ALT_FRAMES frames)...")
                val alt3840 = runSurfaceMain10Path(
                    eglExecutor = eglExecutor,
                    codecName = hwMain10Encoder.name,
                    width = 3840,
                    height = 2160,
                    frameCount = ALT_FRAMES,
                    label = "4C-2 3840x2160 Main10 Surface",
                    log = log
                )
                appendOutcome(sb, "#### 4C-2: `3840x2160` @ 24 fps Main10 (UHD 16:9 alternative, $ALT_FRAMES frames)", alt3840)
            } else {
                sb.appendLine("- 4C-1 (`3072x2144` Main10) & 4C-2 (`3840x2160` Main10): skipped (no hardware Main10 Surface encoder).")
            }

            if (hwAnyEncoder != null) {
                log("Suite 4C: Probing 3088x2160 8-bit HEVC Main ($ALT_FRAMES frames)...")
                val alt8bit = run8BitFlexiblePath(
                    codecName = hwAnyEncoder.name,
                    width = PRIMARY_WIDTH,
                    height = PRIMARY_HEIGHT,
                    frameCount = ALT_FRAMES
                )
                appendOutcome(sb, "#### 4C-3: `3088x2160` @ 24 fps 8-bit `HEVCProfileMain` (YUV420Flexible byte-buffer, $ALT_FRAMES frames)", alt8bit)
            } else {
                sb.appendLine("- 4C-3 (`3088x2160` 8-bit Main): skipped (no hardware HEVC encoder).")
            }
            sb.appendLine()
        } finally {
            eglExecutor.shutdown()
            runCatching { eglExecutor.awaitTermination(5, TimeUnit.SECONDS) }
        }

        val tempAfter = readBatteryTempTenthsC(context)
        val tempDeltaStr = if (tempBefore != null && tempAfter != null) {
            val delta = (tempAfter - tempBefore) / 10.0
            "${if (delta >= 0) "+" else ""}${Camera2Helpers.fmt(delta, 1)} °C"
        } else {
            "unknown"
        }
        sb.appendLine("- Battery temperature (end): ${formatTempTenths(tempAfter)} | Delta: `$tempDeltaStr`")

        // --- Truthful Badge Evaluation ---
        // GPU Budget badge: prefer 4A (Pass 1+2 primary 192-frame completion) if valid, else 4B offscreen (Pass 1+2+3 192-frame).
        val bestGpuMetrics = outcome4A?.gpuMetrics?.takeIf { it.sampleCount == PRIMARY_FRAMES }
            ?: offscreenGpuOnlyMetrics?.takeIf { it.sampleCount == PRIMARY_FRAMES }

        val gpuBadge = when {
            bestGpuMetrics == null -> BadgeStatus.WARN
            bestGpuMetrics.p95Ms < GPU_BUDGET_MS -> BadgeStatus.PASS
            else -> BadgeStatus.FAIL
        }

        // Primary 3088x2160 10-bit HEVC badge: ONLY from 4A or 4B (never 4C!).
        val r4A = outcome4A
        val r4B = outcome4B
        val pass4A = r4A.error == null && r4A.encodedFrames >= PRIMARY_FRAMES && r4A.verifiedMain10
        val pass4B = r4B != null && r4B.error == null && r4B.encodedFrames >= PRIMARY_FRAMES && r4B.verifiedMain10
        val ambiguous4A = r4A.error == null && r4A.encodedFrames >= PRIMARY_FRAMES && !r4A.verifiedMain10
        val ambiguous4B = r4B != null && r4B.error == null && r4B.encodedFrames >= PRIMARY_FRAMES && !r4B.verifiedMain10

        val hevc10Badge = when {
            pass4A || pass4B -> BadgeStatus.PASS
            ambiguous4A || ambiguous4B -> BadgeStatus.WARN // encoded, but Main10 profile was not confirmed in outputFormat or bitstream
            hwMain10Encoder == null -> BadgeStatus.WARN
            (r4A.supported && r4A.error != null) || (r4B != null && r4B.supported && r4B.error != null) ->
                BadgeStatus.FAIL
            else -> BadgeStatus.WARN
        }

        sb.appendLine("- Suite 4 Badges: GPU (< ${GPU_BUDGET_MS} ms)=`${gpuBadge.displayLabel}`, 3088x2160 10-bit HEVC=`${hevc10Badge.displayLabel}` (4A verifiedMain10=`$pass4A`, 4B verifiedMain10=`$pass4B`)")
        log("Suite 4 complete: GPU=${gpuBadge.displayLabel}, HEVC10=${hevc10Badge.displayLabel}, tempDelta=$tempDeltaStr")

        return Suite4Output(
            markdown = sb.toString().trimEnd(),
            gpuBudgetBadge = gpuBadge,
            hevc10BitBadge = hevc10Badge
        )
    }

    private fun runSurfaceMain10Path(
        eglExecutor: ExecutorService,
        codecName: String,
        width: Int,
        height: Int,
        frameCount: Int,
        label: String,
        log: (String) -> Unit
    ): EncodeProbeOutcome {
        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var gpuHandle = 0L
        var drainThread: Thread? = null
        val notes = mutableListOf<String>()
        var effectiveBitrate = TARGET_BITRATE
        var rcModeName = "default"
        var configured = false

        val encodedFrames = AtomicInteger(0)
        val totalOutputBytes = AtomicLong(0L)
        val outFormatRef = AtomicReference<MediaFormat?>(null)
        val drainErrorRef = AtomicReference<Throwable?>(null)
        val eosLatch = CountDownLatch(1)

        try {
            val (bitrate, rcCode, rcLabel) = queryBitrateAndRc(codecName, TARGET_BITRATE)
            effectiveBitrate = bitrate
            rcModeName = rcLabel

            codec = MediaCodec.createByCodecName(codecName)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (rcCode != null) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, rcCode)
                }
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()
            configured = true
            notes.add("Surface hardware RGB->YUV conversion matrix/range is controlled by the encoder/driver and recorded via outputFormat.")

            // Create EGL 10-bit R10G10B10A2 window surface runner strictly on the EGL owner thread.
            val surfForEgl = inputSurface
            gpuHandle = eglExecutor.submit(Callable {
                NativeBridge.createGpuRunner(surfForEgl, width, height, 0)
            }).get(15, TimeUnit.SECONDS)
            if (gpuHandle == 0L) {
                throw IllegalStateException("createGpuRunner(path=0) returned handle 0")
            }

            // Start asynchronous output drain thread so Surface BufferQueue never deadlocks.
            val activeCodec = codec
            drainThread = Thread({
                drainEncoderUntilEos(activeCodec, encodedFrames, totalOutputBytes, outFormatRef, drainErrorRef, eosLatch)
            }, "HevcDrain-$label").apply { start() }

            val gpuSamplesNs = LongArray(frameCount)
            val wallStartNs = System.nanoTime()
            val epochNs = 1_000_000_000L

            for (n in 0 until frameCount) {
                val ptsNs = epochNs + (n.toLong() * 1_000_000_000L) / TARGET_FPS.toLong()
                val h = gpuHandle
                val elapsedGpuNs = eglExecutor.submit(Callable {
                    NativeBridge.renderGpuFrame(h, n.toLong(), ptsNs)
                }).get(10, TimeUnit.SECONDS)
                gpuSamplesNs[n] = elapsedGpuNs
                drainErrorRef.get()?.let { throw it }
            }

            codec.signalEndOfInputStream()
            val drainedEos = eosLatch.await(15, TimeUnit.SECONDS)
            val wallElapsedMs = (System.nanoTime() - wallStartNs) / 1_000_000.0
            if (!drainedEos) {
                notes.add("Encoder EOS drain timed out after 15s (frames received=${encodedFrames.get()})")
            }

            // Destroy EGL runner AFTER encoder EOS/drain and BEFORE releasing inputSurface (per SPEC).
            val hToDestroy = gpuHandle
            gpuHandle = 0L
            eglExecutor.submit { NativeBridge.destroyGpuRunner(hToDestroy) }.get(5, TimeUnit.SECONDS)

            val outFmt = outFormatRef.get() ?: runCatching { codec.outputFormat }.getOrNull()
            val (outProfile, bitstreamProfile, verifiedMain10) = inspectHevcOutputProfile(outFmt)
            val metrics = summarizeGpuNs(gpuSamplesNs)

            val drainErr = drainErrorRef.get()
            if (drainErr != null) {
                throw drainErr
            }

            log("$label: GPU p50=${Camera2Helpers.fmt(metrics.p50Ms, 2)}ms p95=${Camera2Helpers.fmt(metrics.p95Ms, 2)}ms | encoded=${encodedFrames.get()}/$frameCount, verifiedMain10=$verifiedMain10")
            return EncodeProbeOutcome(
                label = label,
                attempted = true,
                supported = true,
                encodedFrames = encodedFrames.get(),
                totalOutputBytes = totalOutputBytes.get(),
                wallElapsedMs = wallElapsedMs,
                gpuMetrics = metrics,
                outputFormatStr = outFmt?.toString() ?: "unavailable",
                outputProfileCode = outProfile,
                bitstreamGeneralProfileIdc = bitstreamProfile,
                effectiveBitrate = effectiveBitrate,
                rateControlMode = rcModeName,
                verifiedMain10 = verifiedMain10,
                error = if (!drainedEos) "Timed out waiting for encoder EOS" else null,
                notes = notes
            )
        } catch (t: Throwable) {
            val root = unwrapExecutionException(t)
            val errMsg = "${root::class.java.simpleName}: ${root.message}"
            log("$label failed: $errMsg")
            return EncodeProbeOutcome(
                label = label,
                attempted = true,
                supported = configured,
                encodedFrames = encodedFrames.get(),
                totalOutputBytes = totalOutputBytes.get(),
                wallElapsedMs = 0.0,
                gpuMetrics = null,
                outputFormatStr = outFormatRef.get()?.toString() ?: "unavailable",
                outputProfileCode = null,
                bitstreamGeneralProfileIdc = null,
                effectiveBitrate = effectiveBitrate,
                rateControlMode = rcModeName,
                verifiedMain10 = false,
                error = errMsg,
                notes = notes
            )
        } finally {
            if (gpuHandle != 0L) {
                val h = gpuHandle
                gpuHandle = 0L
                runCatching { eglExecutor.submit { NativeBridge.destroyGpuRunner(h) }.get(5, TimeUnit.SECONDS) }
            }
            runCatching { codec?.stop() }
            runCatching { drainThread?.join(1500L) }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
        }
    }

    private data class P010RunBundle(
        val offscreenGpuMetrics: GpuTimingMetrics?,
        val avgCopyP010Ms: Double?,
        val offscreenError: String?,
        val encodeOutcome: EncodeProbeOutcome?
    )

    private fun runP010Path(
        eglExecutor: ExecutorService,
        encoderInfo: HevcEncoderAuditInfo?,
        width: Int,
        height: Int,
        frameCount: Int,
        log: (String) -> Unit
    ): P010RunBundle {
        val dummySt = SurfaceTexture(0)
        val dummySurface = Surface(dummySt)
        var gpuHandle = 0L
        val tightBytes = width * height * 3
        val tightBuf = ByteBuffer.allocateDirect(tightBytes)

        var codec: MediaCodec? = null
        var drainThread: Thread? = null
        val encodedFrames = AtomicInteger(0)
        val totalOutputBytes = AtomicLong(0L)
        val outFormatRef = AtomicReference<MediaFormat?>(null)
        val drainErrorRef = AtomicReference<Throwable?>(null)
        val eosLatch = CountDownLatch(1)

        try {
            gpuHandle = eglExecutor.submit(Callable {
                NativeBridge.createGpuRunner(dummySurface, width, height, 1)
            }).get(15, TimeUnit.SECONDS)
            if (gpuHandle == 0L) {
                throw IllegalStateException("createGpuRunner(path=1) returned handle 0")
            }

            val canTryCodecP010 = encoderInfo != null && encoderInfo.isHardware && encoderInfo.supportsMain10 && encoderInfo.supportsP010
            var codecActive = false
            var codecError: String? = null
            var effectiveBitrate = TARGET_BITRATE
            var rcModeName = "default"
            val notes = mutableListOf<String>()

            if (!canTryCodecP010) {
                codecError = "Hardware Main10 encoder does not advertise COLOR_FormatYUVP010 (running Rust GPU Pass 1+2+3 + copyP010 verification only)"
            } else {
                try {
                    val (br, rcCode, rcLabel) = queryBitrateAndRc(encoderInfo!!.name, TARGET_BITRATE)
                    effectiveBitrate = br
                    rcModeName = rcLabel
                    codec = MediaCodec.createByCodecName(encoderInfo.name)
                    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FORMAT_YUV_P010)
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                        setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        if (rcCode != null) setInteger(MediaFormat.KEY_BITRATE_MODE, rcCode)
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                    }
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.start()
                    codecActive = true
                    val activeCodec = codec
                    drainThread = Thread({
                        drainEncoderUntilEos(activeCodec, encodedFrames, totalOutputBytes, outFormatRef, drainErrorRef, eosLatch)
                    }, "HevcDrain-4B-P010").apply { start() }
                } catch (t: Throwable) {
                    codecError = "MediaCodec P010 configure/start failed: ${t::class.java.simpleName}: ${t.message}"
                    runCatching { codec?.release() }
                    codec = null
                }
            }

            val gpuSamplesNs = LongArray(frameCount)
            var totalCopyNs = 0L
            var copyCount = 0
            val wallStartNs = System.nanoTime()

            for (n in 0 until frameCount) {
                val ptsNs = (n.toLong() * 1_000_000_000L) / TARGET_FPS.toLong()
                val h = gpuHandle
                val elapsedGpuNs = eglExecutor.submit(Callable {
                    NativeBridge.renderGpuFrame(h, n.toLong(), ptsNs)
                }).get(10, TimeUnit.SECONDS)
                gpuSamplesNs[n] = elapsedGpuNs

                // Copy P010 on every frame when feeding codec, or first 16 frames + last frame for readback timing when codec P010 unsupported
                if (codecActive || n < 16 || n == frameCount - 1) {
                    val c0 = System.nanoTime()
                    val copied = eglExecutor.submit(Callable {
                        NativeBridge.copyP010(h, tightBuf, 0, tightBytes)
                    }).get(10, TimeUnit.SECONDS)
                    totalCopyNs += (System.nanoTime() - c0)
                    copyCount += 1
                    if (copied != tightBytes) {
                        throw IllegalStateException("copyP010 returned $copied bytes, expected $tightBytes")
                    }
                }

                if (codecActive && codec != null) {
                    val inIdx = codec.dequeueInputBuffer(5_000_000L)
                    if (inIdx < 0) {
                        codecError = "dequeueInputBuffer timed out on frame $n"
                        codecActive = false
                    } else {
                        val ptsUs = (n.toLong() * 1_000_000L) / TARGET_FPS.toLong()
                        val repackResult = repackTightP010ToCodecInput(
                            codec = codec,
                            inputIndex = inIdx,
                            tightP010 = tightBuf,
                            width = width,
                            height = height
                        )
                        if (repackResult.error != null) {
                            // Explicitly reject unknown/vendor-specific layouts rather than assuming tight layout!
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            codecError = repackResult.error
                            notes.add("InputFormat reported: `${runCatching { codec.inputFormat.toString() }.getOrDefault("unavailable")}`")
                            codecActive = false
                        } else {
                            if (n == 0 && repackResult.layoutDescription != null) {
                                notes.add("Verified P010 input layout: ${repackResult.layoutDescription}")
                            }
                            codec.queueInputBuffer(inIdx, 0, repackResult.bytesQueued, ptsUs, 0)
                        }
                    }
                }
            }

            var eosDrained = false
            if (codecActive && codec != null) {
                val eosIdx = codec.dequeueInputBuffer(5_000_000L)
                if (eosIdx >= 0) {
                    val finalPtsUs = (frameCount.toLong() * 1_000_000L) / TARGET_FPS.toLong()
                    codec.queueInputBuffer(eosIdx, 0, 0, finalPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                eosDrained = eosLatch.await(15, TimeUnit.SECONDS)
            }
            val wallElapsedMs = (System.nanoTime() - wallStartNs) / 1_000_000.0
            val gpuMetrics = summarizeGpuNs(gpuSamplesNs)
            val avgCopyMs = if (copyCount > 0) (totalCopyNs.toDouble() / copyCount) / 1e6 else 0.0

            val outFmt = outFormatRef.get() ?: runCatching { codec?.outputFormat }.getOrNull()
            val (outProfile, bitstreamProfile, verifiedMain10) = inspectHevcOutputProfile(outFmt)
            val finalErr = codecError ?: drainErrorRef.get()?.let { "${it::class.java.simpleName}: ${it.message}" }
                ?: if (codecActive && !eosDrained) "Timed out waiting for P010 encoder EOS" else null

            val encodeOutcome = EncodeProbeOutcome(
                label = "4B P010 3088x2160 Main10",
                attempted = canTryCodecP010,
                supported = canTryCodecP010,
                encodedFrames = encodedFrames.get(),
                totalOutputBytes = totalOutputBytes.get(),
                wallElapsedMs = wallElapsedMs,
                gpuMetrics = gpuMetrics,
                outputFormatStr = outFmt?.toString() ?: "n/a",
                outputProfileCode = outProfile,
                bitstreamGeneralProfileIdc = bitstreamProfile,
                effectiveBitrate = effectiveBitrate,
                rateControlMode = rcModeName,
                verifiedMain10 = verifiedMain10,
                error = finalErr,
                notes = notes
            )

            return P010RunBundle(
                offscreenGpuMetrics = gpuMetrics,
                avgCopyP010Ms = avgCopyMs,
                offscreenError = null,
                encodeOutcome = encodeOutcome
            )
        } catch (t: Throwable) {
            val root = unwrapExecutionException(t)
            val err = "${root::class.java.simpleName}: ${root.message}"
            log("Suite 4B error: $err")
            return P010RunBundle(
                offscreenGpuMetrics = null,
                avgCopyP010Ms = null,
                offscreenError = err,
                encodeOutcome = null
            )
        } finally {
            if (gpuHandle != 0L) {
                val h = gpuHandle
                gpuHandle = 0L
                runCatching { eglExecutor.submit { NativeBridge.destroyGpuRunner(h) }.get(5, TimeUnit.SECONDS) }
            }
            runCatching { codec?.stop() }
            runCatching { drainThread?.join(1500L) }
            runCatching { codec?.release() }
            runCatching { dummySurface.release() }
            runCatching { dummySt.release() }
        }
    }

    private data class P010RepackResult(
        val bytesQueued: Int,
        val layoutDescription: String?,
        val error: String?
    )

    private fun repackTightP010ToCodecInput(
        codec: MediaCodec,
        inputIndex: Int,
        tightP010: ByteBuffer,
        width: Int,
        height: Int
    ): P010RepackResult {
        val rowBytes = width * 2
        val yPlaneBytes = rowBytes * height
        val uvRows = height / 2

        // Prefer getInputImage() when available: provides unambiguous plane buffers, rowStride, and pixelStride.
        val inputImage = runCatching { codec.getInputImage(inputIndex) }.getOrNull()
        if (inputImage != null) {
            try {
                val planes = inputImage.planes
                if (inputImage.format == IMAGE_FORMAT_YCBCR_P010 && planes.size >= 2 && planes[0].pixelStride == 2) {
                    val yPlane = planes[0]
                    val yDst = yPlane.buffer
                    val yStride = yPlane.rowStride
                    if (yStride < rowBytes) {
                        return P010RepackResult(0, null, "Rejected P010 inputImage: yPlane.rowStride ($yStride) < rowBytes ($rowBytes)")
                    }
                    val rowScratch = ByteArray(rowBytes)
                    // Copy Y plane row-by-row
                    for (r in 0 until height) {
                        tightP010.position(r * rowBytes)
                        tightP010.get(rowScratch, 0, rowBytes)
                        yDst.position(r * yStride)
                        yDst.put(rowScratch, 0, rowBytes)
                    }

                    val uPlane = planes[1]
                    if (uPlane.pixelStride == 4) {
                        // Semi-planar interleaved CbCr16 (standard P010)
                        val uvDst = uPlane.buffer
                        val uvStride = uPlane.rowStride
                        if (uvStride < rowBytes) {
                            return P010RepackResult(0, null, "Rejected P010 inputImage: uvPlane.rowStride ($uvStride) < rowBytes ($rowBytes)")
                        }
                        for (r in 0 until uvRows) {
                            tightP010.position(yPlaneBytes + r * rowBytes)
                            tightP010.get(rowScratch, 0, rowBytes)
                            uvDst.position(r * uvStride)
                            uvDst.put(rowScratch, 0, rowBytes)
                        }
                        val totalQueued = yStride * height + uvStride * uvRows
                        return P010RepackResult(
                            bytesQueued = totalQueued.coerceAtMost(codec.getInputBuffer(inputIndex)?.capacity() ?: totalQueued),
                            layoutDescription = "Image(YCBCR_P010) semi-planar yStride=$yStride uvStride=$uvStride",
                            error = null
                        )
                    } else if (planes.size >= 3 && uPlane.pixelStride == 2 && planes[2].pixelStride == 2) {
                        // Planar 16-bit U and V
                        val uDst = uPlane.buffer
                        val vDst = planes[2].buffer
                        val uStride = uPlane.rowStride
                        val vStride = planes[2].rowStride
                        val halfW = width / 2
                        val uRow = ByteArray(halfW * 2)
                        val vRow = ByteArray(halfW * 2)
                        for (r in 0 until uvRows) {
                            tightP010.position(yPlaneBytes + r * rowBytes)
                            tightP010.get(rowScratch, 0, rowBytes)
                            for (x in 0 until halfW) {
                                uRow[x * 2] = rowScratch[x * 4]
                                uRow[x * 2 + 1] = rowScratch[x * 4 + 1]
                                vRow[x * 2] = rowScratch[x * 4 + 2]
                                vRow[x * 2 + 1] = rowScratch[x * 4 + 3]
                            }
                            uDst.position(r * uStride)
                            uDst.put(uRow)
                            vDst.position(r * vStride)
                            vDst.put(vRow)
                        }
                        val cap = codec.getInputBuffer(inputIndex)?.capacity() ?: (width * height * 3)
                        return P010RepackResult(
                            bytesQueued = cap,
                            layoutDescription = "Image(YCBCR_P010) planar yStride=$yStride uStride=$uStride vStride=$vStride",
                            error = null
                        )
                    }
                }
            } finally {
                runCatching { inputImage.close() }
            }
        }

        // Fallback check: inspect explicit KEY_STRIDE & KEY_SLICE_HEIGHT in inputFormat ONLY if unambiguous.
        val inFmt = runCatching { codec.inputFormat }.getOrNull()
        val dstBuf = codec.getInputBuffer(inputIndex)
        if (inFmt != null && dstBuf != null &&
            inFmt.containsKey(MediaFormat.KEY_STRIDE) &&
            inFmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)
        ) {
            val stride = inFmt.getInteger(MediaFormat.KEY_STRIDE)
            val sliceHeight = inFmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT)
            // Only accept unambiguous byte stride >= width*2 (never guess pixel vs byte stride when ambiguous!)
            val needBytes = stride.toLong() * sliceHeight.toLong() + stride.toLong() * uvRows.toLong()
            if (stride >= rowBytes && (stride % 2 == 0) && sliceHeight >= height && needBytes <= dstBuf.capacity().toLong()) {
                val rowScratch = ByteArray(rowBytes)
                dstBuf.clear()
                for (r in 0 until height) {
                    tightP010.position(r * rowBytes)
                    tightP010.get(rowScratch, 0, rowBytes)
                    dstBuf.position(r * stride)
                    dstBuf.put(rowScratch, 0, rowBytes)
                }
                val uvBase = stride * sliceHeight
                for (r in 0 until uvRows) {
                    tightP010.position(yPlaneBytes + r * rowBytes)
                    tightP010.get(rowScratch, 0, rowBytes)
                    dstBuf.position(uvBase + r * stride)
                    dstBuf.put(rowScratch, 0, rowBytes)
                }
                return P010RepackResult(
                    bytesQueued = needBytes.toInt(),
                    layoutDescription = "ByteBuffer explicit byte-stride=$stride sliceHeight=$sliceHeight",
                    error = null
                )
            }
        }

        return P010RepackResult(
            bytesQueued = 0,
            layoutDescription = null,
            error = "Rejected unknown/flexible/vendor-specific P010 input buffer layout (refusing to assume tight layout)"
        )
    }

    private fun run8BitFlexiblePath(
        codecName: String,
        width: Int,
        height: Int,
        frameCount: Int
    ): EncodeProbeOutcome {
        var codec: MediaCodec? = null
        var drainThread: Thread? = null
        val encodedFrames = AtomicInteger(0)
        val totalOutputBytes = AtomicLong(0L)
        val outFormatRef = AtomicReference<MediaFormat?>(null)
        val drainErrorRef = AtomicReference<Throwable?>(null)
        val eosLatch = CountDownLatch(1)
        var effectiveBitrate = 60_000_000
        var rcModeName = "default"
        var configured = false

        try {
            val (br, rcCode, rcLabel) = queryBitrateAndRc(codecName, 60_000_000)
            effectiveBitrate = br
            rcModeName = rcLabel

            codec = MediaCodec.createByCodecName(codecName)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, TARGET_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (rcCode != null) setInteger(MediaFormat.KEY_BITRATE_MODE, rcCode)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            configured = true

            val activeCodec = codec
            drainThread = Thread({
                drainEncoderUntilEos(activeCodec, encodedFrames, totalOutputBytes, outFormatRef, drainErrorRef, eosLatch)
            }, "HevcDrain-4C-8bit").apply { start() }

            val yRow = ByteArray(width) { x -> ((x * 255) / width).toByte() }
            val wallStartNs = System.nanoTime()

            for (n in 0 until frameCount) {
                val idx = codec.dequeueInputBuffer(5_000_000L)
                if (idx < 0) throw IllegalStateException("8-bit encoder dequeueInputBuffer timed out at frame $n")
                val ptsUs = (n.toLong() * 1_000_000L) / TARGET_FPS.toLong()
                val img = codec.getInputImage(idx)
                var queuedSize = width * height * 3 / 2
                if (img != null) {
                    try {
                        val yPlane = img.planes[0]
                        val yBuf = yPlane.buffer
                        val yStride = yPlane.rowStride
                        yRow[0] = (n and 0xFF).toByte()
                        for (r in 0 until height) {
                            yBuf.position(r * yStride)
                            yBuf.put(yRow, 0, width)
                        }
                        for (p in 1 until img.planes.size) {
                            val pb = img.planes[p].buffer
                            pb.clear()
                            val neutral = ByteArray(minOf(pb.remaining(), 4096)) { 128.toByte() }
                            while (pb.remaining() > 0) {
                                pb.put(neutral, 0, minOf(neutral.size, pb.remaining()))
                            }
                        }
                        queuedSize = codec.getInputBuffer(idx)?.capacity() ?: queuedSize
                    } finally {
                        runCatching { img.close() }
                    }
                } else {
                    val buf = codec.getInputBuffer(idx)
                        ?: throw IllegalStateException("8-bit encoder input buffer null")
                    buf.clear()
                    val fill = ByteArray(4096) { ((n * 7) and 0xFF).toByte() }
                    var left = minOf(queuedSize, buf.capacity())
                    while (left > 0) {
                        val chunk = minOf(fill.size, left)
                        buf.put(fill, 0, chunk)
                        left -= chunk
                    }
                    queuedSize = minOf(queuedSize, buf.capacity())
                }
                codec.queueInputBuffer(idx, 0, queuedSize, ptsUs, 0)
            }

            val eosIdx = codec.dequeueInputBuffer(5_000_000L)
            if (eosIdx >= 0) {
                codec.queueInputBuffer(
                    eosIdx,
                    0,
                    0,
                    (frameCount.toLong() * 1_000_000L) / TARGET_FPS.toLong(),
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            val drained = eosLatch.await(15, TimeUnit.SECONDS)
            val wallElapsedMs = (System.nanoTime() - wallStartNs) / 1_000_000.0
            val outFmt = outFormatRef.get() ?: runCatching { codec.outputFormat }.getOrNull()
            val (outProfile, bitstreamProfile, verifiedMain10) = inspectHevcOutputProfile(outFmt)

            return EncodeProbeOutcome(
                label = "4C-3 8-bit HEVC Main",
                attempted = true,
                supported = true,
                encodedFrames = encodedFrames.get(),
                totalOutputBytes = totalOutputBytes.get(),
                wallElapsedMs = wallElapsedMs,
                gpuMetrics = null,
                outputFormatStr = outFmt?.toString() ?: "unavailable",
                outputProfileCode = outProfile,
                bitstreamGeneralProfileIdc = bitstreamProfile,
                effectiveBitrate = effectiveBitrate,
                rateControlMode = rcModeName,
                verifiedMain10 = verifiedMain10,
                error = drainErrorRef.get()?.message ?: if (!drained) "Timed out waiting for EOS" else null,
                notes = listOf("8-bit baseline probe; never promoted to 10-bit badge.")
            )
        } catch (t: Throwable) {
            return EncodeProbeOutcome(
                label = "4C-3 8-bit HEVC Main",
                attempted = true,
                supported = configured,
                encodedFrames = encodedFrames.get(),
                totalOutputBytes = totalOutputBytes.get(),
                wallElapsedMs = 0.0,
                gpuMetrics = null,
                outputFormatStr = outFormatRef.get()?.toString() ?: "unavailable",
                outputProfileCode = null,
                bitstreamGeneralProfileIdc = null,
                effectiveBitrate = effectiveBitrate,
                rateControlMode = rcModeName,
                verifiedMain10 = false,
                error = "${t::class.java.simpleName}: ${t.message}",
                notes = emptyList()
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { drainThread?.join(1500L) }
            runCatching { codec?.release() }
        }
    }

    private fun drainEncoderUntilEos(
        codec: MediaCodec,
        encodedFrames: AtomicInteger,
        totalOutputBytes: AtomicLong,
        outFormatRef: AtomicReference<MediaFormat?>,
        drainErrorRef: AtomicReference<Throwable?>,
        eosLatch: CountDownLatch
    ) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, 25_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outFormatRef.set(codec.outputFormat)
                    }
                    outIdx >= 0 -> {
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (!isConfig && info.size > 0) {
                            encodedFrames.incrementAndGet()
                            totalOutputBytes.addAndGet(info.size.toLong())
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (isEos) break
                    }
                }
            }
        } catch (t: Throwable) {
            drainErrorRef.set(t)
        } finally {
            eosLatch.countDown()
        }
    }

    private fun queryBitrateAndRc(codecName: String, requestedBitrate: Int): Triple<Int, Int?, String> {
        return try {
            val info = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.name == codecName }
            val caps = info?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            val maxBr = caps?.videoCapabilities?.bitrateRange?.upper
            val effectiveBr = if (maxBr != null && maxBr > 0) minOf(requestedBitrate, maxBr) else requestedBitrate
            val ec = caps?.encoderCapabilities
            when {
                ec?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true ->
                    Triple(effectiveBr, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, "CBR")
                ec?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true ->
                    Triple(effectiveBr, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, "VBR")
                else ->
                    Triple(effectiveBr, null, "default")
            }
        } catch (_: Throwable) {
            Triple(requestedBitrate, null, "default")
        }
    }

    private fun inspectHevcOutputProfile(outFmt: MediaFormat?): Triple<Int?, Int?, Boolean> {
        if (outFmt == null) return Triple(null, null, false)
        val fmtProfile = if (outFmt.containsKey(MediaFormat.KEY_PROFILE)) {
            runCatching { outFmt.getInteger(MediaFormat.KEY_PROFILE) }.getOrNull()
        } else {
            null
        }
        val csd0 = runCatching { outFmt.getByteBuffer("csd-0") }.getOrNull()
        val bitstreamProfileIdc = if (csd0 != null) parseHevcGeneralProfileIdc(csd0) else null

        val fmtIsMain10 = fmtProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
            fmtProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
            fmtProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        val bitstreamIsMain10 = bitstreamProfileIdc == 2
        val bitstreamExplicitly8Bit = bitstreamProfileIdc == 1
        val fmtExplicitly8Bit = fmtProfile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain

        val verified = (fmtIsMain10 || bitstreamIsMain10) && !bitstreamExplicitly8Bit && !fmtExplicitly8Bit
        return Triple(fmtProfile, bitstreamProfileIdc, verified)
    }

    /**
     * Parses `general_profile_idc` from HEVC Annex-B `csd-0` (VPS type 32 or SPS type 33).
     * Returns 1 for Main (8-bit), 2 for Main10 (10-bit), or null if not parseable.
     */
    private fun parseHevcGeneralProfileIdc(csdBuf: ByteBuffer): Int? {
        val dup = csdBuf.duplicate()
        val bytes = ByteArray(dup.remaining())
        dup.get(bytes)

        var i = 0
        while (i + 5 < bytes.size) {
            val startLen = when {
                i + 4 < bytes.size && bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() &&
                    bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte() -> 4
                bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (startLen == 0) {
                i += 1
                continue
            }
            val nalStart = i + startLen
            var nalEnd = nalStart + 2
            while (nalEnd + 3 <= bytes.size) {
                if (bytes[nalEnd] == 0.toByte() && bytes[nalEnd + 1] == 0.toByte() &&
                    (bytes[nalEnd + 2] == 1.toByte() || (nalEnd + 3 < bytes.size && bytes[nalEnd + 2] == 0.toByte() && bytes[nalEnd + 3] == 1.toByte()))
                ) {
                    break
                }
                nalEnd += 1
            }
            if (nalEnd + 3 > bytes.size) nalEnd = bytes.size

            if (nalStart + 2 < nalEnd) {
                val nalType = (bytes[nalStart].toInt() ushr 1) and 0x3F
                if (nalType == 32 || nalType == 33) {
                    // Strip emulation-prevention 0x03 bytes from RBSP payload (after 2-byte NAL header)
                    val rbsp = ByteArray(minOf(32, nalEnd - (nalStart + 2)))
                    var outLen = 0
                    var p = nalStart + 2
                    var zeros = 0
                    while (p < nalEnd && outLen < rbsp.size) {
                        val b = bytes[p]
                        if (zeros == 2 && b == 3.toByte()) {
                            zeros = 0
                            p += 1
                            continue
                        }
                        rbsp[outLen++] = b
                        zeros = if (b == 0.toByte()) zeros + 1 else 0
                        p += 1
                    }
                    // VPS (32): profile_tier_level starts at RBSP byte 4; SPS (33): starts at RBSP byte 1.
                    val ptlByteIdx = if (nalType == 32) 4 else 1
                    if (outLen > ptlByteIdx) {
                        return rbsp[ptlByteIdx].toInt() and 0x1F
                    }
                }
            }
            i = nalEnd
        }
        return null
    }

    private fun summarizeGpuNs(samplesNs: LongArray): GpuTimingMetrics {
        val sortedMs = samplesNs.map { it / 1_000_000.0 }.sorted()
        fun pct(q: Double): Double {
            val idx = (ceil(q * sortedMs.size).toInt() - 1).coerceIn(0, sortedMs.lastIndex)
            return sortedMs[idx]
        }
        val avg = sortedMs.average()
        return GpuTimingMetrics(
            sampleCount = sortedMs.size,
            p50Ms = pct(0.50),
            p95Ms = pct(0.95),
            maxMs = sortedMs.last(),
            avgMs = avg
        )
    }

    private fun appendOutcome(sb: StringBuilder, heading: String, o: EncodeProbeOutcome) {
        sb.appendLine(heading)
        appendOutcomeBody(sb, o)
    }

    private fun appendOutcomeBody(sb: StringBuilder, o: EncodeProbeOutcome) {
        sb.appendLine("- Attempted=`${o.attempted}` | Supported=`${o.supported}` | Configured bitrate=`${o.effectiveBitrate / 1_000_000.0} Mbps` (rc=`${o.rateControlMode}`)")
        if (o.gpuMetrics != null) {
            val g = o.gpuMetrics
            sb.appendLine("- GPU completed work (GLES 3.1 `glFenceSync` + monotonic clock, GPU-only before swap, n=${g.sampleCount}): p50=`${Camera2Helpers.fmt(g.p50Ms, 2)} ms`, p95=`${Camera2Helpers.fmt(g.p95Ms, 2)} ms`, max=`${Camera2Helpers.fmt(g.maxMs, 2)} ms`, avg=`${Camera2Helpers.fmt(g.avgMs, 2)} ms`")
        }
        val encFps = if (o.wallElapsedMs > 0.0) o.encodedFrames * 1000.0 / o.wallElapsedMs else 0.0
        val avgMbps = if (o.encodedFrames > 0) (o.totalOutputBytes * 8.0 * TARGET_FPS) / (o.encodedFrames * 1_000_000.0) else 0.0
        sb.appendLine("- Encoder output: frames=`${o.encodedFrames}`, totalBytes=`${o.totalOutputBytes}`, wallTime=`${Camera2Helpers.fmt(o.wallElapsedMs, 1)} ms` (end-to-end throughput=`${Camera2Helpers.fmt(encFps, 2)} fps`), streamBitrate=`${Camera2Helpers.fmt(avgMbps, 2)} Mbps`")
        val profStr = o.outputProfileCode?.let { Suite1StaticAudit.hevcProfileName(it) } ?: "omitted"
        val bsStr = when (o.bitstreamGeneralProfileIdc) {
            1 -> "Main (idc=1, 8-bit)"
            2 -> "Main10 (idc=2, 10-bit)"
            null -> "unavailable"
            else -> "idc=${o.bitstreamGeneralProfileIdc}"
        }
        sb.appendLine("- Profile verification: `outputFormat[profile]`=`$profStr`, HEVC `csd-0` `general_profile_idc`=`$bsStr`, verifiedMain10=`${o.verifiedMain10}`")
        sb.appendLine("- Actual `outputFormat`: `${o.outputFormatStr}`")
        for (note in o.notes) {
            sb.appendLine("- Note: $note")
        }
        if (o.error != null) {
            sb.appendLine("- Error: `${o.error}`")
        }
    }

    private fun readBatteryTempTenthsC(context: Context): Int? {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val raw = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            if (raw == Int.MIN_VALUE || raw < -500 || raw > 1500) null else raw
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatTempTenths(tenths: Int?): String =
        if (tenths == null) "`unknown`" else "`${Camera2Helpers.fmt(tenths / 10.0, 1)} °C` ($tenths tenths °C)"

    private fun unwrapExecutionException(t: Throwable): Throwable =
        if (t is java.util.concurrent.ExecutionException && t.cause != null) t.cause!! else t
}
