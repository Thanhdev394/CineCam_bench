package com.cinemacam.benchmark

import android.view.Surface
import java.nio.ByteBuffer

object NativeBridge {
    val loadError: String? = try {
        System.loadLibrary("cinemacam_core")
        null
    } catch (t: Throwable) {
        "${t::class.java.simpleName}: ${t.message}"
    }

    val isLoaded: Boolean
        get() = loadError == null

    @JvmStatic
    external fun createTiming(): Long

    @JvmStatic
    external fun pushTimestamp(handle: Long, timestampNs: Long)

    @JvmStatic
    external fun timingSummary(handle: Long): DoubleArray

    @JvmStatic
    external fun destroyTiming(handle: Long)

    @JvmStatic
    external fun auditRaw16(
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
        width: Int,
        height: Int,
        rowStride: Int
    ): DoubleArray

    @JvmStatic
    external fun logc4Curve(points: Int): FloatArray

    @JvmStatic
    external fun cameraRgbToLogc4(
        rgb: DoubleArray,
        matrixRowMajor: DoubleArray,
        wb: DoubleArray,
        exposureStops: Double
    ): DoubleArray

    @JvmStatic
    external fun createGpuRunner(
        surface: Surface,
        width: Int,
        height: Int,
        path: Int
    ): Long

    @JvmStatic
    external fun renderGpuFrame(
        handle: Long,
        frameIndex: Long,
        presentationNs: Long
    ): Long

    @JvmStatic
    external fun copyP010(
        handle: Long,
        destination: ByteBuffer,
        offset: Int,
        length: Int
    ): Int

    @JvmStatic
    external fun destroyGpuRunner(handle: Long)

    @JvmStatic
    external fun renderReport(
        device: Array<String>,
        suiteDetails: Array<String>,
        badges: IntArray,
        timingHandle: Long,
        rawAudit: DoubleArray
    ): String
}
