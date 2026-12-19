package com.cinemacam.benchmark

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Surface

object Suite1StaticAudit {

    private const val COLOR_FORMAT_YUV_P010 = 0x00000036 // 54 (API 33+)
    private const val IMAGE_FORMAT_YCBCR_P010 = 54 // API 31+

    fun run(context: Context, log: (String) -> Unit): Suite1Output {
        val sb = StringBuilder()
        val backCameras = mutableListOf<BackCameraAuditInfo>()
        val hevcEncoders = mutableListOf<HevcEncoderAuditInfo>()

        sb.appendLine("> Note: Every advertised sensor model (e.g. S5KGN8), capability, stream size, and min frame duration is treated as a hypothesis until verified by live capture/encode. Static stream configurations do not prove a valid simultaneous session.")
        sb.appendLine()

        // --- Part 1: Camera2 Static Audit ---
        sb.appendLine("### Back-Facing Camera2 IDs")
        sb.appendLine()
        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val topLevelIds = manager.cameraIdList.toList()
            val allCandidateIds = linkedMapOf<String, Boolean>() // id -> isPhysicalOnly

            for (id in topLevelIds) {
                val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    allCandidateIds[id] = false
                    val physicals = runCatching { chars.physicalCameraIds }.getOrDefault(emptySet())
                    for (pid in physicals) {
                        if (!allCandidateIds.containsKey(pid)) {
                            allCandidateIds[pid] = true
                        }
                    }
                }
            }

            if (allCandidateIds.isEmpty()) {
                sb.appendLine("- No back-facing Camera2 IDs found.")
            }

            for ((camId, isPhysicalOnly) in allCandidateIds) {
                log("Suite 1: Auditing back camera ID $camId" + if (isPhysicalOnly) " (physical)" else "")
                val chars = try {
                    manager.getCameraCharacteristics(camId)
                } catch (t: Throwable) {
                    sb.appendLine("#### Camera ID `$camId` (read error)")
                    sb.appendLine("- Error reading CameraCharacteristics: `${t::class.java.simpleName}: ${t.message}`")
                    sb.appendLine()
                    continue
                }

                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

                val hwLevel = Camera2Helpers.hardwareLevelName(
                    chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                )
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
                val capNames = caps.map { Camera2Helpers.capabilityName(it) }
                val hasRawCap = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                val hasTenBitCap = caps.contains(18) // REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT

                val tonemapModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toList() ?: emptyList()
                val hasContrastCurve = tonemapModes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                val maxCurvePoints = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS)

                var supportsHlg10 = false
                val dynamicRangeDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val drp = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                    if (drp == null) {
                        "unknown (null)"
                    } else {
                        val profiles = drp.supportedProfiles
                        supportsHlg10 = profiles.contains(android.hardware.camera2.params.DynamicRangeProfiles.HLG10)
                        val names = profiles.map { Camera2Helpers.dynamicRangeProfileName(it) }
                        val hlgConstraints = if (supportsHlg10) {
                            val c = drp.getProfileCaptureRequestConstraints(
                                android.hardware.camera2.params.DynamicRangeProfiles.HLG10
                            )
                            if (c.isEmpty()) "none" else c.joinToString(", ") {
                                Camera2Helpers.dynamicRangeProfileName(it)
                            }
                        } else {
                            "n/a"
                        }
                        "profiles=[${names.joinToString(", ")}]; HLG10 concurrent constraints=[$hlgConstraints]"
                    }
                } else {
                    "unsupported (requires API 33+, device is API ${Build.VERSION.SDK_INT})"
                }

                val cfa = Camera2Helpers.cfaName(
                    chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                )
                val blackPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                val blackStr = if (blackPattern != null) {
                    val vals = IntArray(4)
                    blackPattern.copyTo(vals, 0)
                    vals.joinToString(", ", "[", "]")
                } else {
                    "unknown"
                }
                val whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)?.toString() ?: "unknown"
                val fm1 = Camera2Helpers.formatColorSpaceTransformExact(
                    chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
                )
                val fm2 = Camera2Helpers.formatColorSpaceTransformExact(
                    chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
                )
                val illum1 = Camera2Helpers.illuminantName(
                    chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)
                )
                val illum2 = Camera2Helpers.illuminantName(
                    chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()
                )

                val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.toShortString() ?: "unknown"
                val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.toString() ?: "unknown"
                val preCorrection = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)?.toShortString() ?: "unknown"
                val cropType = when (chars.get(CameraCharacteristics.SCALER_CROPPING_TYPE)) {
                    CameraCharacteristics.SCALER_CROPPING_TYPE_CENTER_ONLY -> "CENTER_ONLY"
                    CameraCharacteristics.SCALER_CROPPING_TYPE_FREEFORM -> "FREEFORM"
                    null -> "unknown"
                    else -> "OTHER"
                }
                val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)?.let {
                    Camera2Helpers.fmt(it, 2)
                } ?: "unknown"
                val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                    "${it.lower} ns .. ${it.upper} ns"
                } ?: "unknown"
                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let {
                    "${it.lower} .. ${it.upper}"
                } ?: "unknown"
                val maxFrameDur = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)?.let {
                    "$it ns"
                } ?: "unknown"
                val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.joinToString(", ") { "[${it.lower}, ${it.upper}]" } ?: "unknown"
                val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
                    ?.joinToString(", ") { Camera2Helpers.edgeModeName(it) } ?: "unknown"
                val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                    ?.joinToString(", ") { Camera2Helpers.nrModeName(it) } ?: "unknown"
                val physicalIds = runCatching { chars.physicalCameraIds }.getOrDefault(emptySet())

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val rawSizes = mutableListOf<Pair<Int, Int>>()
                val p010Sizes = mutableListOf<Pair<Int, Int>>()
                val yuvSizes = mutableListOf<Pair<Int, Int>>()

                fun dumpFormat(formatName: String, formatCode: Int, collector: MutableList<Pair<Int, Int>>?): String {
                    if (map == null) return "  - $formatName: unknown (null StreamConfigurationMap)"
                    val sizes = runCatching { map.getOutputSizes(formatCode) }.getOrNull()
                    if (sizes == null || sizes.isEmpty()) {
                        return "  - $formatName: none"
                    }
                    val entries = sizes.sortedByDescending { it.width.toLong() * it.height.toLong() }.map { sz ->
                        collector?.add(sz.width to sz.height)
                        val minDur = runCatching { map.getOutputMinFrameDuration(formatCode, sz) }.getOrDefault(0L)
                        val stall = runCatching { map.getOutputStallDuration(formatCode, sz) }.getOrDefault(0L)
                        val minDurStr = if (minDur > 0L) {
                            "${minDur}ns (${Camera2Helpers.fmt(1e9 / minDur.toDouble(), 2)}fps)"
                        } else {
                            "unknown"
                        }
                        val stallStr = if (stall > 0L) "${stall}ns" else "unknown(0)"
                        "${sz.width}x${sz.height} [minDur=$minDurStr, stall=$stallStr]"
                    }
                    return "  - $formatName (${sizes.size}): ${entries.joinToString("; ")}"
                }

                val rawSensorLine = dumpFormat("RAW_SENSOR", ImageFormat.RAW_SENSOR, rawSizes)
                val raw10Line = dumpFormat("RAW10", ImageFormat.RAW10, null)
                val yuvLine = dumpFormat("YUV_420_888", ImageFormat.YUV_420_888, yuvSizes)
                val p010Line = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    dumpFormat("YCBCR_P010", IMAGE_FORMAT_YCBCR_P010, p010Sizes)
                } else {
                    "  - YCBCR_P010: unsupported on API ${Build.VERSION.SDK_INT} (requires API 31+)"
                }

                sb.appendLine("#### Camera ID `$camId`" + if (isPhysicalOnly) " (physical sub-camera)" else " (logical/top-level)")
                sb.appendLine("- Hardware level: `$hwLevel`")
                sb.appendLine("- Physical camera IDs: ${if (physicalIds.isEmpty()) "none" else physicalIds.joinToString(", ")}")
                sb.appendLine("- Capabilities: ${if (capNames.isEmpty()) "unknown" else capNames.joinToString(", ")}")
                sb.appendLine("- RAW capability: `$hasRawCap` | 10-bit Dynamic Range capability: `$hasTenBitCap`")
                sb.appendLine("- Dynamic range profiles: $dynamicRangeDesc")
                sb.appendLine("- Tonemap modes: ${if (tonemapModes.isEmpty()) "unknown" else tonemapModes.joinToString(", ") { Camera2Helpers.tonemapModeName(it) }} | `TONEMAP_MAX_CURVE_POINTS`: ${maxCurvePoints ?: "unknown"}")
                sb.appendLine("- CFA: `$cfa` | Static Black Level: `$blackStr` | Static White Level: `$whiteLevel`")
                sb.appendLine("- `FORWARD_MATRIX1` (exact rational, row-major): `$fm1` | Illuminant 1: `$illum1`")
                sb.appendLine("- `FORWARD_MATRIX2` (exact rational, row-major): `$fm2` | Illuminant 2: `$illum2`")
                sb.appendLine("- Pixel array: `$pixelArray` | Active array: `$activeArray` | Pre-correction array: `$preCorrection`")
                sb.appendLine("- Crop type: `$cropType` | Max digital zoom: `$maxZoom`")
                sb.appendLine("- Exposure range: `$expRange` | ISO range: `$isoRange` | Max frame duration: `$maxFrameDur`")
                sb.appendLine("- AE FPS ranges: $fpsRanges")
                sb.appendLine("- Edge modes: $edgeModes | Noise reduction modes: $nrModes")
                sb.appendLine("- Stream configurations:")
                sb.appendLine(rawSensorLine)
                sb.appendLine(raw10Line)
                sb.appendLine(yuvLine)
                sb.appendLine(p010Line)
                sb.appendLine()

                backCameras.add(
                    BackCameraAuditInfo(
                        cameraId = camId,
                        isPhysicalOnly = isPhysicalOnly,
                        supportsRaw = hasRawCap && rawSizes.isNotEmpty(),
                        hasRaw4096x3072 = rawSizes.any { it.first == 4096 && it.second == 3072 },
                        supportsHlg10 = supportsHlg10,
                        supportsContrastCurve = hasContrastCurve,
                        tonemapMaxCurvePoints = maxCurvePoints,
                        rawSizes = rawSizes,
                        p010Sizes = p010Sizes,
                        yuvSizes = yuvSizes
                    )
                )
            }
        } catch (t: Throwable) {
            sb.appendLine("- Camera2 enumeration error: `${t::class.java.simpleName}: ${t.message}`")
            sb.appendLine()
        }

        // --- Part 2: MediaCodecList video/hevc Audit + Independent Configure/Start Probes ---
        sb.appendLine("### Hardware & Software `video/hevc` Encoders (`MediaCodecList`)")
        sb.appendLine()
        try {
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            val allHevcEncoders = codecList.codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
            }

            if (allHevcEncoders.isEmpty()) {
                sb.appendLine("- No `video/hevc` encoders reported by `MediaCodecList`.")
            }

            val probeSizes = listOf(
                Triple(3088, 2160, 24.0),
                Triple(3072, 2144, 24.0),
                Triple(3840, 2160, 24.0)
            )

            for (info in allHevcEncoders) {
                val isHw = info.isHardwareAccelerated
                val isSw = info.isSoftwareOnly
                val isVendor = info.isVendor
                val canonical = info.canonicalName
                log("Suite 1: Auditing HEVC encoder ${info.name} (hw=$isHw)")

                val caps = try {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                } catch (t: Throwable) {
                    sb.appendLine("#### Encoder `${info.name}` (capabilities error: `${t.message}`)")
                    sb.appendLine()
                    continue
                }

                val profiles = caps.profileLevels?.map { pl ->
                    "${hevcProfileName(pl.profile)}@${hevcLevelName(pl.level)}"
                } ?: emptyList()
                val supportsMain10 = caps.profileLevels?.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                } == true

                val colorFormats = caps.colorFormats?.toList() ?: emptyList()
                val colorFormatNames = colorFormats.map { colorFormatName(it) }
                val supportsSurface = colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                val supportsP010 = colorFormats.contains(COLOR_FORMAT_YUV_P010)

                val vc = caps.videoCapabilities
                val ec = caps.encoderCapabilities
                val bitrateRange = vc?.bitrateRange?.let { "${it.lower}..${it.upper} bps" } ?: "unknown"
                val fpsRange = vc?.supportedFrameRates?.let { "${it.lower}..${it.upper} fps" } ?: "unknown"
                val widthRange = vc?.supportedWidths?.let { "${it.lower}..${it.upper} (align ${vc.widthAlignment})" } ?: "unknown"
                val heightRange = vc?.supportedHeights?.let { "${it.lower}..${it.upper} (align ${vc.heightAlignment})" } ?: "unknown"
                val rcModes = if (ec != null) {
                    listOf(
                        "CBR" to ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR),
                        "VBR" to ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR),
                        "CQ" to ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)
                    ).joinToString(", ") { "${it.first}=${it.second}" }
                } else {
                    "unknown"
                }

                val sup3088 = vc?.areSizeAndRateSupported(3088, 2160, 24.0) == true
                val sup3072 = vc?.areSizeAndRateSupported(3072, 2144, 24.0) == true
                val sup3840 = vc?.areSizeAndRateSupported(3840, 2160, 24.0) == true

                sb.appendLine("#### Encoder `${info.name}` (canonical=`$canonical`, hw=`$isHw`, sw=`$isSw`, vendor=`$isVendor`)")
                sb.appendLine("- Supports `HEVCProfileMain10`: `$supportsMain10`")
                sb.appendLine("- Profile/Levels: ${if (profiles.isEmpty()) "none" else profiles.joinToString(", ")}")
                sb.appendLine("- Color formats: ${if (colorFormatNames.isEmpty()) "none" else colorFormatNames.joinToString(", ")}")
                sb.appendLine("- Width range: `$widthRange` | Height range: `$heightRange`")
                sb.appendLine("- Bitrate range: `$bitrateRange` | Frame rate range: `$fpsRange` | Rate control: `$rcModes`")
                sb.appendLine("- `areSizeAndRateSupported`: `3088x2160@24`=`$sup3088`, `3072x2144@24`=`$sup3072`, `3840x2160@24`=`$sup3840`")

                // Independent configure/start probes for hardware encoders (support queries alone are not proof)
                if (isHw) {
                    sb.appendLine("- Independent `configure/start` probes (Main10 if supported, else Main):")
                    val probeProfile = if (supportsMain10) {
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                    } else {
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                    }
                    val targetBitrate = (vc?.bitrateRange?.upper ?: 120_000_000).coerceAtMost(120_000_000)

                    for ((w, h, fps) in probeSizes) {
                        val advertised = vc?.areSizeAndRateSupported(w, h, fps) == true
                        if (supportsSurface) {
                            val res = probeConfigureStart(
                                codecName = info.name,
                                width = w,
                                height = h,
                                fps = fps.toInt(),
                                bitrate = targetBitrate,
                                profile = probeProfile,
                                colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                                isSurface = true
                            )
                            sb.appendLine("  - `${w}x${h}@${fps.toInt()}` Surface (advertised=$advertised, profile=${hevcProfileName(probeProfile)}): $res")
                        }
                        if (supportsP010) {
                            val res = probeConfigureStart(
                                codecName = info.name,
                                width = w,
                                height = h,
                                fps = fps.toInt(),
                                bitrate = targetBitrate,
                                profile = probeProfile,
                                colorFormat = COLOR_FORMAT_YUV_P010,
                                isSurface = false
                            )
                            sb.appendLine("  - `${w}x${h}@${fps.toInt()}` P010 (advertised=$advertised, profile=${hevcProfileName(probeProfile)}): $res")
                        }
                    }
                }
                sb.appendLine()

                hevcEncoders.add(
                    HevcEncoderAuditInfo(
                        name = info.name,
                        isHardware = isHw,
                        supportsMain10 = supportsMain10,
                        supportsSurface = supportsSurface,
                        supportsP010 = supportsP010,
                        maxBitrate = vc?.bitrateRange?.upper,
                        supports3088x2160At24 = sup3088,
                        supports3072x2144At24 = sup3072,
                        supports3840x2160At24 = sup3840
                    )
                )
            }
        } catch (t: Throwable) {
            sb.appendLine("- MediaCodecList audit error: `${t::class.java.simpleName}: ${t.message}`")
            sb.appendLine()
        }

        val primaryCam = backCameras.firstOrNull { !it.isPhysicalOnly && it.hasRaw4096x3072 }?.cameraId
            ?: backCameras.firstOrNull { it.hasRaw4096x3072 }?.cameraId
            ?: backCameras.firstOrNull { !it.isPhysicalOnly }?.cameraId
            ?: backCameras.firstOrNull()?.cameraId
            ?: "unknown"

        return Suite1Output(
            markdown = sb.toString().trimEnd(),
            backCameras = backCameras,
            hevcEncoders = hevcEncoders,
            primaryCameraId = primaryCam
        )
    }

    private fun probeConfigureStart(
        codecName: String,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        profile: Int,
        colorFormat: Int,
        isSurface: Boolean
    ): String {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        return try {
            codec = MediaCodec.createByCodecName(codecName)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PROFILE, profile)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            if (isSurface) {
                surface = codec.createInputSurface()
            }
            codec.start()
            val inFmt = runCatching { codec.inputFormat.toString() }.getOrDefault("unavailable")
            val outFmt = runCatching { codec.outputFormat.toString() }.getOrDefault("unavailable")
            "ACCEPTED (inputFormat=`$inFmt`, outputFormat=`$outFmt`)"
        } catch (t: Throwable) {
            "FAILED (`${t::class.java.simpleName}: ${t.message}`)"
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { surface?.release() }
        }
    }

    fun hevcProfileName(profile: Int): String = when (profile) {
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain -> "Main"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 -> "Main10"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMainStill -> "MainStill"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 -> "Main10HDR10"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus -> "Main10HDR10Plus"
        else -> "Profile(0x${profile.toString(16)})"
    }

    private fun hevcLevelName(level: Int): String = "0x${level.toString(16)}"

    @Suppress("DEPRECATION")
    fun colorFormatName(cf: Int): String = when (cf) {
        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface -> "COLOR_FormatSurface(0x7F000789)"
        COLOR_FORMAT_YUV_P010 -> "COLOR_FormatYUVP010(0x36)"
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible -> "COLOR_FormatYUV420Flexible(0x7F420888)"
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar -> "COLOR_FormatYUV420SemiPlanar(21)"
        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar -> "COLOR_FormatYUV420Planar(19)"
        MediaCodecInfo.CodecCapabilities.COLOR_Format32bitABGR2101010 -> "COLOR_Format32bitABGR2101010"
        else -> "0x${cf.toString(16)}"
    }
}
