//! Minimal zero-dependency JNI ABI bindings verified against Android NDK 27 `jni.h`.
#![allow(non_camel_case_types, non_snake_case, dead_code)]

use std::ffi::{c_char, c_void, CString};

pub type jboolean = u8;
pub type jbyte = i8;
pub type jchar = u16;
pub type jshort = i16;
pub type jint = i32;
pub type jlong = i64;
pub type jfloat = f32;
pub type jdouble = f64;
pub type jsize = jint;

pub type jobject = *mut c_void;
pub type jclass = jobject;
pub type jthrowable = jobject;
pub type jstring = jobject;
pub type jarray = jobject;
pub type jbooleanArray = jarray;
pub type jbyteArray = jarray;
pub type jcharArray = jarray;
pub type jshortArray = jarray;
pub type jintArray = jarray;
pub type jlongArray = jarray;
pub type jfloatArray = jarray;
pub type jdoubleArray = jarray;
pub type jobjectArray = jarray;
pub type jweak = jobject;

pub type jfieldID = *mut c_void;
pub type jmethodID = *mut c_void;

pub const JNI_FALSE: jboolean = 0;
pub const JNI_TRUE: jboolean = 1;

pub type JNIEnv = *const JNINativeInterface;

type FnPtr = *const c_void;

/// Exact C layout of `struct JNINativeInterface` (JNI 1.6, 233 function pointers).
#[repr(C)]
pub struct JNINativeInterface {
    // 0..3
    pub reserved0: FnPtr,
    pub reserved1: FnPtr,
    pub reserved2: FnPtr,
    pub reserved3: FnPtr,

    // 4..12
    pub GetVersion: FnPtr,
    pub DefineClass: FnPtr,
    pub FindClass: unsafe extern "system" fn(env: *mut JNIEnv, name: *const c_char) -> jclass,
    pub FromReflectedMethod: FnPtr,
    pub FromReflectedField: FnPtr,
    pub ToReflectedMethod: FnPtr,
    pub GetSuperclass: FnPtr,
    pub IsAssignableFrom: FnPtr,
    pub ToReflectedField: FnPtr,

    // 13..18
    pub Throw: FnPtr,
    pub ThrowNew: unsafe extern "system" fn(
        env: *mut JNIEnv,
        clazz: jclass,
        msg: *const c_char,
    ) -> jint,
    pub ExceptionOccurred: FnPtr,
    pub ExceptionDescribe: FnPtr,
    pub ExceptionClear: unsafe extern "system" fn(env: *mut JNIEnv),
    pub FatalError: FnPtr,

    // 19..26
    pub PushLocalFrame: FnPtr,
    pub PopLocalFrame: FnPtr,
    pub NewGlobalRef: FnPtr,
    pub DeleteGlobalRef: FnPtr,
    pub DeleteLocalRef: unsafe extern "system" fn(env: *mut JNIEnv, obj: jobject),
    pub IsSameObject: FnPtr,
    pub NewLocalRef: FnPtr,
    pub EnsureLocalCapacity: FnPtr,

    // 27..33
    pub AllocObject: FnPtr,
    pub NewObject: FnPtr,
    pub NewObjectV: FnPtr,
    pub NewObjectA: FnPtr,
    pub GetObjectClass: FnPtr,
    pub IsInstanceOf: FnPtr,
    pub GetMethodID: FnPtr,

    // 34..63 (Call<Type>Method{,V,A}: 10 types * 3 = 30)
    pub CallObjectMethod: FnPtr,
    pub CallObjectMethodV: FnPtr,
    pub CallObjectMethodA: FnPtr,
    pub CallBooleanMethod: FnPtr,
    pub CallBooleanMethodV: FnPtr,
    pub CallBooleanMethodA: FnPtr,
    pub CallByteMethod: FnPtr,
    pub CallByteMethodV: FnPtr,
    pub CallByteMethodA: FnPtr,
    pub CallCharMethod: FnPtr,
    pub CallCharMethodV: FnPtr,
    pub CallCharMethodA: FnPtr,
    pub CallShortMethod: FnPtr,
    pub CallShortMethodV: FnPtr,
    pub CallShortMethodA: FnPtr,
    pub CallIntMethod: FnPtr,
    pub CallIntMethodV: FnPtr,
    pub CallIntMethodA: FnPtr,
    pub CallLongMethod: FnPtr,
    pub CallLongMethodV: FnPtr,
    pub CallLongMethodA: FnPtr,
    pub CallFloatMethod: FnPtr,
    pub CallFloatMethodV: FnPtr,
    pub CallFloatMethodA: FnPtr,
    pub CallDoubleMethod: FnPtr,
    pub CallDoubleMethodV: FnPtr,
    pub CallDoubleMethodA: FnPtr,
    pub CallVoidMethod: FnPtr,
    pub CallVoidMethodV: FnPtr,
    pub CallVoidMethodA: FnPtr,

    // 64..93 (CallNonvirtual<Type>Method{,V,A}: 10 types * 3 = 30)
    pub CallNonvirtualObjectMethod: FnPtr,
    pub CallNonvirtualObjectMethodV: FnPtr,
    pub CallNonvirtualObjectMethodA: FnPtr,
    pub CallNonvirtualBooleanMethod: FnPtr,
    pub CallNonvirtualBooleanMethodV: FnPtr,
    pub CallNonvirtualBooleanMethodA: FnPtr,
    pub CallNonvirtualByteMethod: FnPtr,
    pub CallNonvirtualByteMethodV: FnPtr,
    pub CallNonvirtualByteMethodA: FnPtr,
    pub CallNonvirtualCharMethod: FnPtr,
    pub CallNonvirtualCharMethodV: FnPtr,
    pub CallNonvirtualCharMethodA: FnPtr,
    pub CallNonvirtualShortMethod: FnPtr,
    pub CallNonvirtualShortMethodV: FnPtr,
    pub CallNonvirtualShortMethodA: FnPtr,
    pub CallNonvirtualIntMethod: FnPtr,
    pub CallNonvirtualIntMethodV: FnPtr,
    pub CallNonvirtualIntMethodA: FnPtr,
    pub CallNonvirtualLongMethod: FnPtr,
    pub CallNonvirtualLongMethodV: FnPtr,
    pub CallNonvirtualLongMethodA: FnPtr,
    pub CallNonvirtualFloatMethod: FnPtr,
    pub CallNonvirtualFloatMethodV: FnPtr,
    pub CallNonvirtualFloatMethodA: FnPtr,
    pub CallNonvirtualDoubleMethod: FnPtr,
    pub CallNonvirtualDoubleMethodV: FnPtr,
    pub CallNonvirtualDoubleMethodA: FnPtr,
    pub CallNonvirtualVoidMethod: FnPtr,
    pub CallNonvirtualVoidMethodV: FnPtr,
    pub CallNonvirtualVoidMethodA: FnPtr,

    // 94..112 (GetFieldID + 9 Get + 9 Set = 19)
    pub GetFieldID: FnPtr,
    pub GetObjectField: FnPtr,
    pub GetBooleanField: FnPtr,
    pub GetByteField: FnPtr,
    pub GetCharField: FnPtr,
    pub GetShortField: FnPtr,
    pub GetIntField: FnPtr,
    pub GetLongField: FnPtr,
    pub GetFloatField: FnPtr,
    pub GetDoubleField: FnPtr,
    pub SetObjectField: FnPtr,
    pub SetBooleanField: FnPtr,
    pub SetByteField: FnPtr,
    pub SetCharField: FnPtr,
    pub SetShortField: FnPtr,
    pub SetIntField: FnPtr,
    pub SetLongField: FnPtr,
    pub SetFloatField: FnPtr,
    pub SetDoubleField: FnPtr,

    // 113..143 (GetStaticMethodID + 10 * 3 = 31)
    pub GetStaticMethodID: FnPtr,
    pub CallStaticObjectMethod: FnPtr,
    pub CallStaticObjectMethodV: FnPtr,
    pub CallStaticObjectMethodA: FnPtr,
    pub CallStaticBooleanMethod: FnPtr,
    pub CallStaticBooleanMethodV: FnPtr,
    pub CallStaticBooleanMethodA: FnPtr,
    pub CallStaticByteMethod: FnPtr,
    pub CallStaticByteMethodV: FnPtr,
    pub CallStaticByteMethodA: FnPtr,
    pub CallStaticCharMethod: FnPtr,
    pub CallStaticCharMethodV: FnPtr,
    pub CallStaticCharMethodA: FnPtr,
    pub CallStaticShortMethod: FnPtr,
    pub CallStaticShortMethodV: FnPtr,
    pub CallStaticShortMethodA: FnPtr,
    pub CallStaticIntMethod: FnPtr,
    pub CallStaticIntMethodV: FnPtr,
    pub CallStaticIntMethodA: FnPtr,
    pub CallStaticLongMethod: FnPtr,
    pub CallStaticLongMethodV: FnPtr,
    pub CallStaticLongMethodA: FnPtr,
    pub CallStaticFloatMethod: FnPtr,
    pub CallStaticFloatMethodV: FnPtr,
    pub CallStaticFloatMethodA: FnPtr,
    pub CallStaticDoubleMethod: FnPtr,
    pub CallStaticDoubleMethodV: FnPtr,
    pub CallStaticDoubleMethodA: FnPtr,
    pub CallStaticVoidMethod: FnPtr,
    pub CallStaticVoidMethodV: FnPtr,
    pub CallStaticVoidMethodA: FnPtr,

    // 144..162 (GetStaticFieldID + 9 Get + 9 Set = 19)
    pub GetStaticFieldID: FnPtr,
    pub GetStaticObjectField: FnPtr,
    pub GetStaticBooleanField: FnPtr,
    pub GetStaticByteField: FnPtr,
    pub GetStaticCharField: FnPtr,
    pub GetStaticShortField: FnPtr,
    pub GetStaticIntField: FnPtr,
    pub GetStaticLongField: FnPtr,
    pub GetStaticFloatField: FnPtr,
    pub GetStaticDoubleField: FnPtr,
    pub SetStaticObjectField: FnPtr,
    pub SetStaticBooleanField: FnPtr,
    pub SetStaticByteField: FnPtr,
    pub SetStaticCharField: FnPtr,
    pub SetStaticShortField: FnPtr,
    pub SetStaticIntField: FnPtr,
    pub SetStaticLongField: FnPtr,
    pub SetStaticFloatField: FnPtr,
    pub SetStaticDoubleField: FnPtr,

    // 163..170 (Strings)
    pub NewString:
        unsafe extern "system" fn(env: *mut JNIEnv, unicode: *const jchar, len: jsize) -> jstring,
    pub GetStringLength: unsafe extern "system" fn(env: *mut JNIEnv, s: jstring) -> jsize,
    pub GetStringChars: unsafe extern "system" fn(
        env: *mut JNIEnv,
        s: jstring,
        is_copy: *mut jboolean,
    ) -> *const jchar,
    pub ReleaseStringChars:
        unsafe extern "system" fn(env: *mut JNIEnv, s: jstring, chars: *const jchar),
    pub NewStringUTF: FnPtr,
    pub GetStringUTFLength: FnPtr,
    pub GetStringUTFChars: FnPtr,
    pub ReleaseStringUTFChars: FnPtr,

    // 171..174 (Object arrays & length)
    pub GetArrayLength: unsafe extern "system" fn(env: *mut JNIEnv, array: jarray) -> jsize,
    pub NewObjectArray: FnPtr,
    pub GetObjectArrayElement: unsafe extern "system" fn(
        env: *mut JNIEnv,
        array: jobjectArray,
        index: jsize,
    ) -> jobject,
    pub SetObjectArrayElement: FnPtr,

    // 175..182 (New<Prim>Array)
    pub NewBooleanArray: FnPtr,
    pub NewByteArray: FnPtr,
    pub NewCharArray: FnPtr,
    pub NewShortArray: FnPtr,
    pub NewIntArray: FnPtr,
    pub NewLongArray: FnPtr,
    pub NewFloatArray: unsafe extern "system" fn(env: *mut JNIEnv, len: jsize) -> jfloatArray,
    pub NewDoubleArray: unsafe extern "system" fn(env: *mut JNIEnv, len: jsize) -> jdoubleArray,

    // 183..190 (Get<Prim>ArrayElements)
    pub GetBooleanArrayElements: FnPtr,
    pub GetByteArrayElements: FnPtr,
    pub GetCharArrayElements: FnPtr,
    pub GetShortArrayElements: FnPtr,
    pub GetIntArrayElements: FnPtr,
    pub GetLongArrayElements: FnPtr,
    pub GetFloatArrayElements: FnPtr,
    pub GetDoubleArrayElements: FnPtr,

    // 191..198 (Release<Prim>ArrayElements)
    pub ReleaseBooleanArrayElements: FnPtr,
    pub ReleaseByteArrayElements: FnPtr,
    pub ReleaseCharArrayElements: FnPtr,
    pub ReleaseShortArrayElements: FnPtr,
    pub ReleaseIntArrayElements: FnPtr,
    pub ReleaseLongArrayElements: FnPtr,
    pub ReleaseFloatArrayElements: FnPtr,
    pub ReleaseDoubleArrayElements: FnPtr,

    // 199..206 (Get<Prim>ArrayRegion)
    pub GetBooleanArrayRegion: FnPtr,
    pub GetByteArrayRegion: FnPtr,
    pub GetCharArrayRegion: FnPtr,
    pub GetShortArrayRegion: FnPtr,
    pub GetIntArrayRegion: unsafe extern "system" fn(
        env: *mut JNIEnv,
        array: jintArray,
        start: jsize,
        len: jsize,
        buf: *mut jint,
    ),
    pub GetLongArrayRegion: FnPtr,
    pub GetFloatArrayRegion: FnPtr,
    pub GetDoubleArrayRegion: unsafe extern "system" fn(
        env: *mut JNIEnv,
        array: jdoubleArray,
        start: jsize,
        len: jsize,
        buf: *mut jdouble,
    ),

    // 207..214 (Set<Prim>ArrayRegion)
    pub SetBooleanArrayRegion: FnPtr,
    pub SetByteArrayRegion: FnPtr,
    pub SetCharArrayRegion: FnPtr,
    pub SetShortArrayRegion: FnPtr,
    pub SetIntArrayRegion: FnPtr,
    pub SetLongArrayRegion: FnPtr,
    pub SetFloatArrayRegion: unsafe extern "system" fn(
        env: *mut JNIEnv,
        array: jfloatArray,
        start: jsize,
        len: jsize,
        buf: *const jfloat,
    ),
    pub SetDoubleArrayRegion: unsafe extern "system" fn(
        env: *mut JNIEnv,
        array: jdoubleArray,
        start: jsize,
        len: jsize,
        buf: *const jdouble,
    ),

    // 215..227
    pub RegisterNatives: FnPtr,
    pub UnregisterNatives: FnPtr,
    pub MonitorEnter: FnPtr,
    pub MonitorExit: FnPtr,
    pub GetJavaVM: FnPtr,
    pub GetStringRegion: FnPtr,
    pub GetStringUTFRegion: FnPtr,
    pub GetPrimitiveArrayCritical: FnPtr,
    pub ReleasePrimitiveArrayCritical: FnPtr,
    pub GetStringCritical: FnPtr,
    pub ReleaseStringCritical: FnPtr,
    pub NewWeakGlobalRef: FnPtr,
    pub DeleteWeakGlobalRef: FnPtr,

    // 228..232
    pub ExceptionCheck: unsafe extern "system" fn(env: *mut JNIEnv) -> jboolean,
    pub NewDirectByteBuffer: FnPtr,
    pub GetDirectBufferAddress:
        unsafe extern "system" fn(env: *mut JNIEnv, buf: jobject) -> *mut c_void,
    pub GetDirectBufferCapacity: unsafe extern "system" fn(env: *mut JNIEnv, buf: jobject) -> jlong,
    pub GetObjectRefType: FnPtr,
}

#[derive(Debug)]
pub enum JniError {
    IllegalArgument(String),
    IllegalState(String),
}

#[inline]
unsafe fn vtable<'a>(env: *mut JNIEnv) -> Result<&'a JNINativeInterface, JniError> {
    if env.is_null() {
        return Err(JniError::IllegalState("Null JNIEnv".into()));
    }
    let funcs = *env;
    if funcs.is_null() {
        return Err(JniError::IllegalState("Null JNINativeInterface".into()));
    }
    Ok(&*funcs)
}

pub unsafe fn throw_exception(env: *mut JNIEnv, class_name: &str, message: &str) {
    let Ok(vt) = vtable(env) else { return };
    if (vt.ExceptionCheck)(env) != JNI_FALSE {
        return;
    }
    let Ok(cls_c) = CString::new(class_name) else {
        return;
    };
    let clean_msg = message.replace('\0', " ");
    let Ok(msg_c) = CString::new(clean_msg) else {
        return;
    };
    let cls = (vt.FindClass)(env, cls_c.as_ptr());
    if !cls.is_null() {
        let _ = (vt.ThrowNew)(env, cls, msg_c.as_ptr());
        (vt.DeleteLocalRef)(env, cls);
    }
}

pub unsafe fn throw_error(env: *mut JNIEnv, err: JniError) {
    match err {
        JniError::IllegalArgument(msg) => {
            throw_exception(env, "java/lang/IllegalArgumentException", &msg)
        }
        JniError::IllegalState(msg) => {
            throw_exception(env, "java/lang/IllegalStateException", &msg)
        }
    }
}

pub unsafe fn direct_buffer_slice<'a>(
    env: *mut JNIEnv,
    buf: jobject,
    offset: jint,
    length: jint,
) -> Result<&'a [u8], JniError> {
    let vt = vtable(env)?;
    if buf.is_null() {
        return Err(JniError::IllegalArgument("ByteBuffer is null".into()));
    }
    if offset < 0 || length < 0 {
        return Err(JniError::IllegalArgument(format!(
            "Negative direct-buffer offset ({offset}) or length ({length})"
        )));
    }
    let addr = (vt.GetDirectBufferAddress)(env, buf);
    let cap = (vt.GetDirectBufferCapacity)(env, buf);
    if addr.is_null() || cap < 0 {
        return Err(JniError::IllegalArgument(
            "ByteBuffer must be a valid direct ByteBuffer".into(),
        ));
    }
    let off_u = offset as usize;
    let len_u = length as usize;
    let cap_u = cap as usize;
    let end = off_u
        .checked_add(len_u)
        .ok_or_else(|| JniError::IllegalArgument("offset + length overflow".into()))?;
    if end > cap_u {
        return Err(JniError::IllegalArgument(format!(
            "Direct buffer slice [{off_u}..{end}] exceeds capacity {cap_u}"
        )));
    }
    if len_u == 0 {
        return Ok(&[]);
    }
    Ok(std::slice::from_raw_parts(
        (addr as *const u8).add(off_u),
        len_u,
    ))
}

pub unsafe fn direct_buffer_slice_mut<'a>(
    env: *mut JNIEnv,
    buf: jobject,
    offset: jint,
    length: jint,
) -> Result<&'a mut [u8], JniError> {
    let vt = vtable(env)?;
    if buf.is_null() {
        return Err(JniError::IllegalArgument("ByteBuffer is null".into()));
    }
    if offset < 0 || length < 0 {
        return Err(JniError::IllegalArgument(format!(
            "Negative direct-buffer offset ({offset}) or length ({length})"
        )));
    }
    let addr = (vt.GetDirectBufferAddress)(env, buf);
    let cap = (vt.GetDirectBufferCapacity)(env, buf);
    if addr.is_null() || cap < 0 {
        return Err(JniError::IllegalArgument(
            "ByteBuffer must be a valid direct ByteBuffer".into(),
        ));
    }
    let off_u = offset as usize;
    let len_u = length as usize;
    let cap_u = cap as usize;
    let end = off_u
        .checked_add(len_u)
        .ok_or_else(|| JniError::IllegalArgument("offset + length overflow".into()))?;
    if end > cap_u {
        return Err(JniError::IllegalArgument(format!(
            "Direct buffer slice [{off_u}..{end}] exceeds capacity {cap_u}"
        )));
    }
    if len_u == 0 {
        return Ok(&mut []);
    }
    Ok(std::slice::from_raw_parts_mut(
        (addr as *mut u8).add(off_u),
        len_u,
    ))
}

pub unsafe fn new_double_array(
    env: *mut JNIEnv,
    values: &[f64],
) -> Result<jdoubleArray, JniError> {
    let vt = vtable(env)?;
    let len = jsize::try_from(values.len())
        .map_err(|_| JniError::IllegalState("DoubleArray length overflow".into()))?;
    let arr = (vt.NewDoubleArray)(env, len);
    if arr.is_null() {
        return Err(JniError::IllegalState("NewDoubleArray returned null".into()));
    }
    if !values.is_empty() {
        (vt.SetDoubleArrayRegion)(env, arr, 0, len, values.as_ptr());
        if (vt.ExceptionCheck)(env) != JNI_FALSE {
            return Err(JniError::IllegalState(
                "JNI exception in SetDoubleArrayRegion".into(),
            ));
        }
    }
    Ok(arr)
}

pub unsafe fn new_float_array(env: *mut JNIEnv, values: &[f32]) -> Result<jfloatArray, JniError> {
    let vt = vtable(env)?;
    let len = jsize::try_from(values.len())
        .map_err(|_| JniError::IllegalState("FloatArray length overflow".into()))?;
    let arr = (vt.NewFloatArray)(env, len);
    if arr.is_null() {
        return Err(JniError::IllegalState("NewFloatArray returned null".into()));
    }
    if !values.is_empty() {
        (vt.SetFloatArrayRegion)(env, arr, 0, len, values.as_ptr());
        if (vt.ExceptionCheck)(env) != JNI_FALSE {
            return Err(JniError::IllegalState(
                "JNI exception in SetFloatArrayRegion".into(),
            ));
        }
    }
    Ok(arr)
}

pub unsafe fn get_double_array(
    env: *mut JNIEnv,
    arr: jdoubleArray,
    name: &str,
) -> Result<Vec<f64>, JniError> {
    let vt = vtable(env)?;
    if arr.is_null() {
        return Err(JniError::IllegalArgument(format!("{name} is null")));
    }
    let len = (vt.GetArrayLength)(env, arr);
    if len < 0 {
        return Err(JniError::IllegalArgument(format!(
            "{name} has invalid length {len}"
        )));
    }
    let mut out = vec![0.0f64; len as usize];
    if len > 0 {
        (vt.GetDoubleArrayRegion)(env, arr, 0, len, out.as_mut_ptr());
        if (vt.ExceptionCheck)(env) != JNI_FALSE {
            return Err(JniError::IllegalState(format!(
                "JNI exception reading {name}"
            )));
        }
    }
    Ok(out)
}

pub unsafe fn get_int_array(
    env: *mut JNIEnv,
    arr: jintArray,
    name: &str,
) -> Result<Vec<i32>, JniError> {
    let vt = vtable(env)?;
    if arr.is_null() {
        return Err(JniError::IllegalArgument(format!("{name} is null")));
    }
    let len = (vt.GetArrayLength)(env, arr);
    if len < 0 {
        return Err(JniError::IllegalArgument(format!(
            "{name} has invalid length {len}"
        )));
    }
    let mut out = vec![0i32; len as usize];
    if len > 0 {
        (vt.GetIntArrayRegion)(env, arr, 0, len, out.as_mut_ptr());
        if (vt.ExceptionCheck)(env) != JNI_FALSE {
            return Err(JniError::IllegalState(format!(
                "JNI exception reading {name}"
            )));
        }
    }
    Ok(out)
}

pub unsafe fn jstring_to_rust(env: *mut JNIEnv, s: jstring) -> Result<String, JniError> {
    let vt = vtable(env)?;
    if s.is_null() {
        return Ok(String::new());
    }
    let len = (vt.GetStringLength)(env, s);
    if len <= 0 {
        return Ok(String::new());
    }
    let chars = (vt.GetStringChars)(env, s, std::ptr::null_mut());
    if chars.is_null() {
        return Err(JniError::IllegalState("GetStringChars returned null".into()));
    }
    let slice = std::slice::from_raw_parts(chars, len as usize);
    let result = String::from_utf16_lossy(slice);
    (vt.ReleaseStringChars)(env, s, chars);
    Ok(result)
}

pub unsafe fn rust_to_jstring(env: *mut JNIEnv, s: &str) -> Result<jstring, JniError> {
    let vt = vtable(env)?;
    let utf16: Vec<u16> = s.encode_utf16().collect();
    let len = jsize::try_from(utf16.len())
        .map_err(|_| JniError::IllegalState("String too large for JNI".into()))?;
    let js = (vt.NewString)(env, utf16.as_ptr(), len);
    if js.is_null() {
        return Err(JniError::IllegalState("NewString returned null".into()));
    }
    Ok(js)
}

pub unsafe fn get_string_array(
    env: *mut JNIEnv,
    arr: jobjectArray,
    expected_len: usize,
    name: &str,
) -> Result<Vec<String>, JniError> {
    let vt = vtable(env)?;
    if arr.is_null() {
        return Err(JniError::IllegalArgument(format!("{name} is null")));
    }
    let len = (vt.GetArrayLength)(env, arr);
    if len as usize != expected_len {
        return Err(JniError::IllegalArgument(format!(
            "{name} must have length {expected_len}, got {len}"
        )));
    }
    let mut out = Vec::with_capacity(expected_len);
    for i in 0..len {
        let elem = (vt.GetObjectArrayElement)(env, arr, i);
        if (vt.ExceptionCheck)(env) != JNI_FALSE {
            return Err(JniError::IllegalState(format!(
                "JNI exception reading {name}[{i}]"
            )));
        }
        let text = jstring_to_rust(env, elem)?;
        if !elem.is_null() {
            (vt.DeleteLocalRef)(env, elem);
        }
        out.push(text);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jni_vtable_has_exact_233_entries() {
        assert_eq!(
            std::mem::size_of::<JNINativeInterface>(),
            233 * std::mem::size_of::<*const c_void>()
        );
    }
}
