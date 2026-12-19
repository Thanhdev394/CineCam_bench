package com.cinemacam.benchmark

import android.annotation.SuppressLint
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object Camera2Helpers {

    @SuppressLint("MissingPermission")
    suspend fun openCameraSuspend(
        manager: CameraManager,
        cameraId: String,
        handler: Handler,
        timeoutMs: Long = 5000L
    ): CameraDevice = withTimeout(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            var openedDevice: CameraDevice? = null
            val callback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    openedDevice = camera
                    if (cont.isActive) {
                        cont.resume(camera)
                    } else {
                        runCatching { camera.close() }
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    if (cont.isActive) {
                        cont.resumeWithException(
                            IllegalStateException("Camera $cameraId disconnected before open completed")
                        )
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    if (cont.isActive) {
                        cont.resumeWithException(
                            IllegalStateException("Camera $cameraId open failed with error code $error")
                        )
                    }
                }
            }
            cont.invokeOnCancellation {
                runCatching { openedDevice?.close() }
            }
            try {
                manager.openCamera(cameraId, callback, handler)
            } catch (t: Throwable) {
                if (cont.isActive) cont.resumeWithException(t)
            }
        }
    }

    suspend fun createSessionSuspend(
        device: CameraDevice,
        outputs: List<OutputConfiguration>,
        executor: Executor,
        timeoutMs: Long = 5000L
    ): CameraCaptureSession = withTimeout(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cont.isActive) {
                        cont.resume(session)
                    } else {
                        runCatching { session.close() }
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (cont.isActive) {
                        cont.resumeWithException(
                            IllegalStateException("CameraCaptureSession onConfigureFailed for camera ${device.id}")
                        )
                    }
                }
            }
            try {
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    executor,
                    stateCallback
                )
                device.createCaptureSession(config)
            } catch (t: Throwable) {
                if (cont.isActive) cont.resumeWithException(t)
            }
        }
    }

    fun hardwareLevelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        null -> "unknown"
        else -> "UNKNOWN($level)"
    }

    fun cfaName(cfa: Int?): String = when (cfa) {
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB (0)"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG (1)"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG (2)"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR (3)"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB (4)"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO -> "MONO (5)"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_NIR -> "NIR (6)"
        null -> "unknown"
        else -> "UNKNOWN($cfa)"
    }

    fun capabilityName(cap: Int): String = when (cap) {
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "SYSTEM_CAMERA"
        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING -> "OFFLINE_PROCESSING"
        16 -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        17 -> "REMOSAIC_REPROCESSING"
        18 -> "DYNAMIC_RANGE_TEN_BIT"
        19 -> "STREAM_USE_CASE"
        20 -> "COLOR_SPACE_PROFILES"
        else -> "CAP($cap)"
    }

    fun tonemapModeName(mode: Int?): String = when (mode) {
        CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE -> "CONTRAST_CURVE"
        CameraMetadata.TONEMAP_MODE_FAST -> "FAST"
        CameraMetadata.TONEMAP_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        CameraMetadata.TONEMAP_MODE_GAMMA_VALUE -> "GAMMA_VALUE"
        CameraMetadata.TONEMAP_MODE_PRESET_CURVE -> "PRESET_CURVE"
        null -> "unknown"
        else -> "MODE($mode)"
    }

    fun edgeModeName(mode: Int?): String = when (mode) {
        CameraMetadata.EDGE_MODE_OFF -> "OFF"
        CameraMetadata.EDGE_MODE_FAST -> "FAST"
        CameraMetadata.EDGE_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG -> "ZSL"
        null -> "unknown"
        else -> "EDGE($mode)"
    }

    fun nrModeName(mode: Int?): String = when (mode) {
        CameraMetadata.NOISE_REDUCTION_MODE_OFF -> "OFF"
        CameraMetadata.NOISE_REDUCTION_MODE_FAST -> "FAST"
        CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL -> "MINIMAL"
        CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG -> "ZSL"
        null -> "unknown"
        else -> "NR($mode)"
    }

    fun illuminantName(code: Int?): String = when (code) {
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT -> "Daylight (1)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT -> "Fluorescent (2)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN -> "Tungsten (3)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLASH -> "Flash (4)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER -> "FineWeather (9)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER -> "CloudyWeather (10)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE -> "Shade (11)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A -> "StandardA (17)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_B -> "StandardB (18)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C -> "StandardC (19)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55 -> "D55 (20)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65 -> "D65 (21)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75 -> "D75 (22)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> "D50 (23)"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN -> "ISOStudioTungsten (24)"
        null -> "unknown"
        else -> "ILLUMINANT($code)"
    }

    /** Formats a Camera2 ColorSpaceTransform as exact rational numbers in row-major 3x3 order. */
    fun formatColorSpaceTransformExact(transform: ColorSpaceTransform?): String {
        if (transform == null) return "unknown"
        val rows = (0 until 3).map { row ->
            val cols = (0 until 3).map { col ->
                val r = transform.getElement(col, row)
                "${r.numerator}/${r.denominator}"
            }
            "[${cols.joinToString(", ")}]"
        }
        return "[${rows.joinToString("; ")}]"
    }

    fun dynamicRangeProfileName(profile: Long): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return "0x${profile.toString(16)}"
        return when (profile) {
            android.hardware.camera2.params.DynamicRangeProfiles.STANDARD -> "STANDARD"
            android.hardware.camera2.params.DynamicRangeProfiles.HLG10 -> "HLG10"
            android.hardware.camera2.params.DynamicRangeProfiles.HDR10 -> "HDR10"
            android.hardware.camera2.params.DynamicRangeProfiles.HDR10_PLUS -> "HDR10_PLUS"
            android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF -> "DOLBY_VISION_10B_HDR_REF"
            android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF_PO -> "DOLBY_VISION_10B_HDR_REF_PO"
            android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM -> "DOLBY_VISION_10B_HDR_OEM"
            android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM_PO -> "DOLBY_VISION_10B_HDR_OEM_PO"
            android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_8B_HDR_REF -> "DOLBY_VISION_8B_HDR_REF"
            android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_8B_HDR_REF_PO -> "DOLBY_VISION_8B_HDR_REF_PO"
            android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_8B_HDR_OEM -> "DOLBY_VISION_8B_HDR_OEM"
            android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_8B_HDR_OEM_PO -> "DOLBY_VISION_8B_HDR_OEM_PO"
            else -> "PROFILE(0x${profile.toString(16)})"
        }
    }

    fun fmt(v: Double, decimals: Int = 3): String =
        String.format(Locale.US, "%.${decimals}f", v)

    fun fmt(v: Float, decimals: Int = 4): String =
        String.format(Locale.US, "%.${decimals}f", v)
}
