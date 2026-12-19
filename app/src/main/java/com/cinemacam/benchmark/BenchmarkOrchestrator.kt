package com.cinemacam.benchmark

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BenchmarkOrchestrator {

    suspend fun runFullBenchmark(
        context: Context,
        hasCameraPermission: Boolean,
        onPhase: (String) -> Unit,
        onLog: (String) -> Unit,
        onBadgesUpdated: (List<BadgeItem>) -> Unit
    ): String = withContext(Dispatchers.Default) {
        val badges = BenchmarkUiState.defaultBadges().toMutableList()
        fun setBadge(index: Int, status: BadgeStatus, note: String) {
            badges[index] = badges[index].copy(status = status, note = note)
            onBadgesUpdated(badges.toList())
        }

        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        onLog("=== CinemaCam Phase 2 Benchmark started at $ts ===")
        onLog("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | ABI: ${Build.SUPPORTED_ABIS.joinToString(",")}")
        if (!NativeBridge.isLoaded) {
            onLog("ERROR: NativeBridge failed to load libcinemacam_core.so: ${NativeBridge.loadError}")
        } else {
            onLog("Rust core loaded: libcinemacam_core.so")
        }

        // --- Suite 1: Static Audit ---
        onPhase("Suite 1/4: Static Camera2 & MediaCodecList Audit")
        val suite1 = try {
            Suite1StaticAudit.run(context, onLog)
        } catch (t: Throwable) {
            onLog("Suite 1 unexpected error: ${t::class.java.simpleName}: ${t.message}")
            Suite1Output(
                markdown = "Suite 1 error: `${t::class.java.simpleName}: ${t.message}`",
                backCameras = emptyList(),
                hevcEncoders = emptyList(),
                primaryCameraId = "unknown"
            )
        }

        // --- Suite 2: Live 8s RAW_SENSOR 4096x3072 @ 24.000 fps + Frame #30 Audit ---
        onPhase("Suite 2/4: Live 8s RAW_SENSOR Open Gate @ 24fps + Frame #30 Audit")
        val suite2 = try {
            Suite2RawCapture.run(context, suite1, hasCameraPermission, onLog)
        } catch (t: Throwable) {
            onLog("Suite 2 unexpected error: ${t::class.java.simpleName}: ${t.message}")
            Suite2Output(
                markdown = "Suite 2 error: `${t::class.java.simpleName}: ${t.message}`",
                raw24fpsBadge = BadgeStatus.FAIL,
                bitDepthBadge = BadgeStatus.WARN,
                timingHandle = 0L,
                rawAudit = DoubleArray(0),
                testedCameraId = suite1.primaryCameraId
            )
        }
        setBadge(0, suite2.raw24fpsBadge, "Camera ${suite2.testedCameraId}")
        setBadge(1, suite2.bitDepthBadge, if (suite2.rawAudit.size == 6) "Lower bound >= ${suite2.rawAudit[5].toInt()}-bit" else "Unverified")

        try {
            // --- Suite 3: Plan B (Separate 5s HLG10 + 5s ISP Custom LogC4 Curve) ---
            onPhase("Suite 3/4: Plan B (5s HLG10 + 5s Custom LogC4 Tonemap Curve)")
            val suite3 = try {
                Suite3PlanB.run(context, suite1, hasCameraPermission, onLog)
            } catch (t: Throwable) {
                onLog("Suite 3 unexpected error: ${t::class.java.simpleName}: ${t.message}")
                Suite3Output(
                    markdown = "Suite 3 error: `${t::class.java.simpleName}: ${t.message}`",
                    hlg10Badge = BadgeStatus.FAIL,
                    customCurveBadge = BadgeStatus.FAIL
                )
            }
            setBadge(2, suite3.hlg10Badge, "API ${Build.VERSION.SDK_INT}")
            setBadge(3, suite3.customCurveBadge, "64-pt LogC4 curve")

            // --- Suite 4: Rust EGL/GLES 3.1 + Real 10-bit HEVC Encode ---
            onPhase("Suite 4/4: Rust GPU Malvar+LogC4+Bicubic & Hardware 10-bit HEVC")
            val suite4 = try {
                Suite4GpuHevcBench.run(context, suite1, onLog)
            } catch (t: Throwable) {
                onLog("Suite 4 unexpected error: ${t::class.java.simpleName}: ${t.message}")
                Suite4Output(
                    markdown = "Suite 4 error: `${t::class.java.simpleName}: ${t.message}`",
                    gpuBudgetBadge = BadgeStatus.FAIL,
                    hevc10BitBadge = BadgeStatus.FAIL
                )
            }
            setBadge(4, suite4.gpuBudgetBadge, "Budget < 41.67 ms")
            setBadge(5, suite4.hevc10BitBadge, "3088x2160 Main10")

            // --- Render Final Markdown via Rust ReportBuilder ---
            onPhase("Rendering Markdown Report via Rust core")
            val deviceMeta = arrayOf(
                Build.MANUFACTURER ?: "unknown",
                Build.MODEL ?: "unknown",
                "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                suite2.testedCameraId
            )
            val suiteDetails = arrayOf(
                suite1.markdown,
                suite2.markdown,
                suite3.markdown,
                suite4.markdown
            )
            val badgeCodes = intArrayOf(
                suite2.raw24fpsBadge.code,
                suite2.bitDepthBadge.code,
                suite3.hlg10Badge.code,
                suite3.customCurveBadge.code,
                suite4.gpuBudgetBadge.code,
                suite4.hevc10BitBadge.code
            )

            val report = if (NativeBridge.isLoaded) {
                try {
                    NativeBridge.renderReport(
                        deviceMeta,
                        suiteDetails,
                        badgeCodes,
                        suite2.timingHandle,
                        suite2.rawAudit
                    )
                } catch (t: Throwable) {
                    onLog("NativeBridge.renderReport error: ${t::class.java.simpleName}: ${t.message}")
                    fallbackMarkdown(deviceMeta, suiteDetails, badges, t.message)
                }
            } else {
                fallbackMarkdown(deviceMeta, suiteDetails, badges, NativeBridge.loadError)
            }

            onLog("=== Benchmark Complete ===")
            onPhase("Complete")
            report
        } finally {
            if (suite2.timingHandle != 0L) {
                runCatching { NativeBridge.destroyTiming(suite2.timingHandle) }
            }
        }
    }

    private fun fallbackMarkdown(
        device: Array<String>,
        suites: Array<String>,
        badges: List<BadgeItem>,
        nativeErr: String?
    ): String = buildString {
        appendLine("# CinemaCam Benchmark (Fallback Renderer)")
        appendLine()
        appendLine("> Warning: Rust `renderReport` was unavailable (`$nativeErr`).")
        appendLine()
        appendLine("## Executive Summary")
        appendLine()
        appendLine("| Benchmark | Status |")
        appendLine("| --- | --- |")
        for (b in badges) {
            appendLine("| ${b.title} | ${b.status.displayLabel} |")
        }
        appendLine()
        appendLine("## Device")
        appendLine("- Manufacturer: ${device[0]}")
        appendLine("- Model: ${device[1]}")
        appendLine("- Android: ${device[2]}")
        appendLine("- Camera ID: ${device[3]}")
        appendLine()
        appendLine("## Suite 1: Static audit\n\n${suites[0]}\n")
        appendLine("## Suite 2: RAW Open Gate\n\n${suites[1]}\n")
        appendLine("## Suite 3: Plan B\n\n${suites[2]}\n")
        appendLine("## Suite 4: GPU and HEVC\n\n${suites[3]}\n")
    }
}
