//! JNI bridge for `com.cinemacam.benchmark.NativeBridge` -> `libcinemacam_core.so`.
//! Strictly implements the Phase 2 contract in `SPEC.md`.

mod gl_ffi;
mod gpu_runner;
mod jni_sys;

use bench_engine::{
    audit_raw16_frame, Badge, DeviceInfo, FrameTimingCollector, RawAuditError, RawAuditResult,
    ReportBuilder, Suite1Result, Suite2Result, Suite3Result, Suite4Result,
};
use color_science::{camera_rgb_to_logc4, generate_logc4_tonemap_curve};
use gpu_runner::GpuRunner;
use jni_sys::*;
use std::panic::{catch_unwind, AssertUnwindSafe};

fn panic_payload_to_string(payload: Box<dyn std::any::Any + Send>) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        format!("Rust panic: {s}")
    } else if let Some(s) = payload.downcast_ref::<String>() {
        format!("Rust panic: {s}")
    } else {
        "Rust panic (non-string payload)".to_string()
    }
}

unsafe fn jni_guard<T, F>(env: *mut JNIEnv, default: T, f: F) -> T
where
    F: FnOnce() -> Result<T, JniError>,
{
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(val)) => val,
        Ok(Err(err)) => {
            throw_error(env, err);
            default
        }
        Err(payload) => {
            throw_exception(
                env,
                "java/lang/IllegalStateException",
                &panic_payload_to_string(payload),
            );
            default
        }
    }
}

fn decode_badge(code: i32) -> Result<Option<Badge>, JniError> {
    match code {
        0 => Ok(None),
        1 => Ok(Some(Badge::Pass)),
        2 => Ok(Some(Badge::Warn)),
        3 => Ok(Some(Badge::Fail)),
        other => Err(JniError::IllegalArgument(format!(
            "Invalid badge code {other}; expected 0=untested, 1=PASS, 2=WARN, 3=FAIL"
        ))),
    }
}

fn decode_raw_audit(values: &[f64]) -> Result<Option<RawAuditResult>, JniError> {
    if values.is_empty() {
        return Ok(None);
    }
    if values.len() != 6 {
        return Err(JniError::IllegalArgument(format!(
            "rawAudit must be empty or have length 6, got {}",
            values.len()
        )));
    }
    if values.iter().any(|v| !v.is_finite()) {
        return Err(JniError::IllegalArgument(
            "rawAudit contains non-finite values".into(),
        ));
    }
    let to_u16 = |v: f64, name: &str| -> Result<u16, JniError> {
        if !(0.0..=65535.0).contains(&v) {
            return Err(JniError::IllegalArgument(format!(
                "rawAudit.{name} out of u16 range: {v}"
            )));
        }
        Ok(v.round() as u16)
    };
    let to_u8 = |v: f64, name: &str| -> Result<u8, JniError> {
        if !(0.0..=255.0).contains(&v) {
            return Err(JniError::IllegalArgument(format!(
                "rawAudit.{name} out of u8 range: {v}"
            )));
        }
        Ok(v.round() as u8)
    };
    Ok(Some(RawAuditResult {
        min: to_u16(values[0], "min")?,
        max: to_u16(values[1], "max")?,
        p50: to_u16(values[2], "p50")?,
        p99: to_u16(values[3], "p99")?,
        non_zero_ratio: values[4],
        inferred_bit_depth: to_u8(values[5], "inferred_bit_depth")?,
    }))
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_createTiming(
    env: *mut JNIEnv,
    _class: jclass,
) -> jlong {
    jni_guard(env, 0, || {
        let boxed = Box::new(FrameTimingCollector::new());
        Ok(Box::into_raw(boxed) as usize as jlong)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_pushTimestamp(
    env: *mut JNIEnv,
    _class: jclass,
    handle: jlong,
    timestamp_ns: jlong,
) {
    jni_guard(env, (), || {
        if handle == 0 {
            return Err(JniError::IllegalArgument(
                "Timing handle is 0 (null)".into(),
            ));
        }
        let collector = &mut *(handle as usize as *mut FrameTimingCollector);
        collector.push_timestamp_ns(timestamp_ns);
        Ok(())
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_timingSummary(
    env: *mut JNIEnv,
    _class: jclass,
    handle: jlong,
) -> jdoubleArray {
    jni_guard(env, std::ptr::null_mut(), || {
        if handle == 0 {
            return Err(JniError::IllegalArgument(
                "Timing handle is 0 (null)".into(),
            ));
        }
        let collector = &*(handle as usize as *const FrameTimingCollector);
        let s = collector.summarize();
        let out = [
            s.frame_count as f64,
            s.duration_sec,
            s.avg_fps,
            s.first_3s_fps,
            s.last_3s_fps,
            s.delta_min_ms,
            s.delta_p50_ms,
            s.delta_p95_ms,
            s.delta_p99_ms,
            s.delta_max_ms,
            s.dropped_frames as f64,
            if s.throttled { 1.0 } else { 0.0 },
            s.invalid_deltas as f64,
        ];
        new_double_array(env, &out)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_destroyTiming(
    env: *mut JNIEnv,
    _class: jclass,
    handle: jlong,
) {
    jni_guard(env, (), || {
        if handle != 0 {
            drop(Box::from_raw(handle as usize as *mut FrameTimingCollector));
        }
        Ok(())
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_auditRaw16(
    env: *mut JNIEnv,
    _class: jclass,
    buffer: jobject,
    offset: jint,
    length: jint,
    width: jint,
    height: jint,
    row_stride: jint,
) -> jdoubleArray {
    jni_guard(env, std::ptr::null_mut(), || {
        if width <= 0 || height <= 0 || row_stride <= 0 {
            return Err(JniError::IllegalArgument(format!(
                "Invalid RAW16 dimensions/stride: width={width}, height={height}, rowStride={row_stride}"
            )));
        }
        let slice = direct_buffer_slice(env, buffer, offset, length)?;
        let res = audit_raw16_frame(slice, width as usize, height as usize, row_stride as usize)
            .map_err(|e| {
                let msg = match e {
                    RawAuditError::Empty => "RAW16 frame dimensions are empty",
                    RawAuditError::StrideTooSmall => "RAW16 rowStride < width * 2",
                    RawAuditError::BufferTooSmall => "RAW16 direct buffer shorter than required frame bytes",
                    RawAuditError::SizeOverflow => "RAW16 size calculation overflow",
                };
                JniError::IllegalArgument(msg.into())
            })?;
        let out = [
            res.min as f64,
            res.max as f64,
            res.p50 as f64,
            res.p99 as f64,
            res.non_zero_ratio,
            res.inferred_bit_depth as f64,
        ];
        new_double_array(env, &out)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_logc4Curve(
    env: *mut JNIEnv,
    _class: jclass,
    points: jint,
) -> jfloatArray {
    jni_guard(env, std::ptr::null_mut(), || {
        if points < 2 {
            return Err(JniError::IllegalArgument(format!(
                "logc4Curve requires at least 2 points, got {points}"
            )));
        }
        let pairs = generate_logc4_tonemap_curve(points as usize);
        let mut flat = Vec::with_capacity(pairs.len() * 2);
        for (x, y) in pairs {
            flat.push(x);
            flat.push(y);
        }
        new_float_array(env, &flat)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_cameraRgbToLogc4(
    env: *mut JNIEnv,
    _class: jclass,
    rgb_arr: jdoubleArray,
    matrix_row_major_arr: jdoubleArray,
    wb_arr: jdoubleArray,
    exposure_stops: jdouble,
) -> jdoubleArray {
    jni_guard(env, std::ptr::null_mut(), || {
        let rgb = get_double_array(env, rgb_arr, "rgb")?;
        let m = get_double_array(env, matrix_row_major_arr, "matrixRowMajor")?;
        let wb = get_double_array(env, wb_arr, "wb")?;
        if rgb.len() != 3 || m.len() != 9 || wb.len() != 3 {
            return Err(JniError::IllegalArgument(format!(
                "Expected lengths rgb=3, matrixRowMajor=9, wb=3; got {}, {}, {}",
                rgb.len(),
                m.len(),
                wb.len()
            )));
        }
        let mat = [
            [m[0], m[1], m[2]],
            [m[3], m[4], m[5]],
            [m[6], m[7], m[8]],
        ];
        let out = camera_rgb_to_logc4(
            [rgb[0], rgb[1], rgb[2]],
            mat,
            [wb[0], wb[1], wb[2]],
            exposure_stops,
        );
        new_double_array(env, &out)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_createGpuRunner(
    env: *mut JNIEnv,
    _class: jclass,
    surface: jobject,
    width: jint,
    height: jint,
    path: jint,
) -> jlong {
    jni_guard(env, 0, || {
        let runner = GpuRunner::create(env, surface, width, height, path)?;
        Ok(Box::into_raw(Box::new(runner)) as usize as jlong)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_renderGpuFrame(
    env: *mut JNIEnv,
    _class: jclass,
    handle: jlong,
    frame_index: jlong,
    presentation_ns: jlong,
) -> jlong {
    jni_guard(env, 0, || {
        if handle == 0 {
            return Err(JniError::IllegalArgument("GPU runner handle is 0".into()));
        }
        let runner = &mut *(handle as usize as *mut GpuRunner);
        runner.render_frame(frame_index, presentation_ns)
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_copyP010(
    env: *mut JNIEnv,
    _class: jclass,
    handle: jlong,
    destination: jobject,
    offset: jint,
    length: jint,
) -> jint {
    jni_guard(env, 0, || {
        if handle == 0 {
            return Err(JniError::IllegalArgument("GPU runner handle is 0".into()));
        }
        let runner = &*(handle as usize as *const GpuRunner);
        let dest = direct_buffer_slice_mut(env, destination, offset, length)?;
        let copied = runner.copy_p010(dest)?;
        jint::try_from(copied)
            .map_err(|_| JniError::IllegalState("Copied byte count overflows jint".into()))
    })
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_destroyGpuRunner(
    env: *mut JNIEnv,
    _class: jclass,
    handle: jlong,
) {
    jni_guard(env, (), || {
        if handle != 0 {
            drop(Box::from_raw(handle as usize as *mut GpuRunner));
        }
        Ok(())
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_cinemacam_benchmark_NativeBridge_renderReport(
    env: *mut JNIEnv,
    _class: jclass,
    device_arr: jobjectArray,
    suite_details_arr: jobjectArray,
    badges_arr: jintArray,
    timing_handle: jlong,
    raw_audit_arr: jdoubleArray,
) -> jstring {
    jni_guard(env, std::ptr::null_mut(), || {
        let device = get_string_array(env, device_arr, 4, "device")?;
        let suites = get_string_array(env, suite_details_arr, 4, "suiteDetails")?;
        let badges = get_int_array(env, badges_arr, "badges")?;
        if badges.len() != 6 {
            return Err(JniError::IllegalArgument(format!(
                "badges must have length 6, got {}",
                badges.len()
            )));
        }
        let raw_audit_vals = get_double_array(env, raw_audit_arr, "rawAudit")?;

        let timing = if timing_handle != 0 {
            let collector = &*(timing_handle as usize as *const FrameTimingCollector);
            Some(collector.summarize())
        } else {
            None
        };
        let raw_audit = decode_raw_audit(&raw_audit_vals)?;

        let report = ReportBuilder {
            device: DeviceInfo {
                manufacturer: device[0].clone(),
                model: device[1].clone(),
                android_version: device[2].clone(),
                camera_id: device[3].clone(),
            },
            suite1: Suite1Result {
                details: suites[0].clone(),
            },
            suite2: Suite2Result {
                raw_24fps: decode_badge(badges[0])?,
                sensor_bit_depth: decode_badge(badges[1])?,
                timing,
                raw_audit,
                details: suites[1].clone(),
            },
            suite3: Suite3Result {
                hlg10: decode_badge(badges[2])?,
                custom_curve: decode_badge(badges[3])?,
                details: suites[2].clone(),
            },
            suite4: Suite4Result {
                gpu_under_budget: decode_badge(badges[4])?,
                hevc_10bit: decode_badge(badges[5])?,
                details: suites[3].clone(),
            },
        };

        let markdown = report.render_markdown();
        rust_to_jstring(env, &markdown)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn badge_decoding_contract() {
        assert_eq!(decode_badge(0).unwrap(), None);
        assert_eq!(decode_badge(1).unwrap(), Some(Badge::Pass));
        assert_eq!(decode_badge(2).unwrap(), Some(Badge::Warn));
        assert_eq!(decode_badge(3).unwrap(), Some(Badge::Fail));
        assert!(decode_badge(-1).is_err());
        assert!(decode_badge(4).is_err());
    }

    #[test]
    fn raw_audit_decoding_contract() {
        assert_eq!(decode_raw_audit(&[]).unwrap(), None);
        let parsed = decode_raw_audit(&[64.0, 4095.0, 512.0, 3900.0, 1.0, 12.0])
            .unwrap()
            .unwrap();
        assert_eq!(parsed.min, 64);
        assert_eq!(parsed.max, 4095);
        assert_eq!(parsed.p50, 512);
        assert_eq!(parsed.p99, 3900);
        assert_eq!(parsed.non_zero_ratio, 1.0);
        assert_eq!(parsed.inferred_bit_depth, 12);
        assert!(decode_raw_audit(&[1.0, 2.0]).is_err());
        assert!(decode_raw_audit(&[f64::NAN, 0.0, 0.0, 0.0, 0.0, 10.0]).is_err());
    }
}
