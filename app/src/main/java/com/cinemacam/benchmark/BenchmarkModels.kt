package com.cinemacam.benchmark

enum class BadgeStatus(val code: Int, val displayLabel: String) {
    UNTESTED(0, "WARN"),
    PASS(1, "PASS"),
    WARN(2, "WARN"),
    FAIL(3, "FAIL")
}

data class BadgeItem(
    val title: String,
    val status: BadgeStatus,
    val note: String = ""
)

data class BackCameraAuditInfo(
    val cameraId: String,
    val isPhysicalOnly: Boolean,
    val supportsRaw: Boolean,
    val hasRaw4096x3072: Boolean,
    val supportsHlg10: Boolean,
    val supportsContrastCurve: Boolean,
    val tonemapMaxCurvePoints: Int?,
    val rawSizes: List<Pair<Int, Int>>,
    val p010Sizes: List<Pair<Int, Int>>,
    val yuvSizes: List<Pair<Int, Int>>
)

data class HevcEncoderAuditInfo(
    val name: String,
    val isHardware: Boolean,
    val supportsMain10: Boolean,
    val supportsSurface: Boolean,
    val supportsP010: Boolean,
    val maxBitrate: Int?,
    val supports3088x2160At24: Boolean,
    val supports3072x2144At24: Boolean,
    val supports3840x2160At24: Boolean
)

data class Suite1Output(
    val markdown: String,
    val backCameras: List<BackCameraAuditInfo>,
    val hevcEncoders: List<HevcEncoderAuditInfo>,
    val primaryCameraId: String
)

data class Suite2Output(
    val markdown: String,
    val raw24fpsBadge: BadgeStatus,
    val bitDepthBadge: BadgeStatus,
    val timingHandle: Long,
    val rawAudit: DoubleArray,
    val testedCameraId: String
)

data class Suite3Output(
    val markdown: String,
    val hlg10Badge: BadgeStatus,
    val customCurveBadge: BadgeStatus
)

data class Suite4Output(
    val markdown: String,
    val gpuBudgetBadge: BadgeStatus,
    val hevc10BitBadge: BadgeStatus
)

data class BenchmarkUiState(
    val isRunning: Boolean = false,
    val currentPhase: String = "Ready",
    val logs: List<String> = emptyList(),
    val badges: List<BadgeItem> = defaultBadges(),
    val fullReportMarkdown: String = "",
    val statusBanner: String? = null
) {
    companion object {
        fun defaultBadges(): List<BadgeItem> = listOf(
            BadgeItem("RAW 24fps Open Gate", BadgeStatus.UNTESTED, "Not yet run"),
            BadgeItem("True Sensor Bit Depth", BadgeStatus.UNTESTED, "Not yet run"),
            BadgeItem("Plan B: 10-bit HLG10", BadgeStatus.UNTESTED, "Not yet run"),
            BadgeItem("Plan B: ISP Custom LogC4 Curve", BadgeStatus.UNTESTED, "Not yet run"),
            BadgeItem("Rust GPU Malvar+LogC4 (< 41.67ms)", BadgeStatus.UNTESTED, "Not yet run"),
            BadgeItem("3088x2160 10-bit HEVC (Surface / P010)", BadgeStatus.UNTESTED, "Not yet run")
        )
    }
}
