//! Native Rust EGL + OpenGL ES 3.1 runner loading Phase 1 shaders directly.
//! Supports Path 0 (10-bit R10G10B10A2 ANativeWindow surface) and Path 1 (tight P010 SSBO offscreen).
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use crate::jni_sys::{jobject, JniError, JNIEnv};

pub const SYNTHETIC_WIDTH: usize = 4096;
pub const SYNTHETIC_HEIGHT: usize = 3072;
pub const SYNTHETIC_BLACK_LEVEL: f32 = 64.0;
pub const SYNTHETIC_WHITE_LEVEL: f32 = 4095.0;
pub const SYNTHETIC_SEED: u32 = 0xC14E_CA40;

pub const PASS1_FRAG_SRC: &str = include_str!("../../../../shaders/pass1_demosaic_logc4.frag");
pub const PASS2_FRAG_SRC: &str = include_str!("../../../../shaders/pass2_crop_bicubic.frag");
pub const PASS3_COMP_SRC: &str = include_str!("../../../../shaders/pass3_pack_p010.comp");

pub const FULLSCREEN_VERT_SRC: &str = r#"#version 310 es
precision highp float;
void main() {
    vec2 pos = vec2((gl_VertexID & 1) << 2, (gl_VertexID & 2) << 1) - 1.0;
    gl_Position = vec4(pos, 0.0, 1.0);
}
"#;

/// Reference D50 forward matrix (row-major) whose row sums match D50 white [0.96422, 1.0, 0.82521].
/// Maps white-balanced linear camera RGB to CIE XYZ D50 without double-applying WB.
pub const FORWARD_MATRIX_D50_ROW_MAJOR: [[f32; 3]; 3] = [
    [0.4360747, 0.3850649, 0.1430804],
    [0.2225045, 0.7168786, 0.0606169],
    [0.0139322, 0.0971045, 0.7141733],
];

/// Explicitly transposes a row-major 3x3 matrix into OpenGL column-major float[9] layout.
pub fn row_major_to_col_major(m: [[f32; 3]; 3]) -> [f32; 9] {
    [
        m[0][0], m[1][0], m[2][0], // column 0
        m[0][1], m[1][1], m[2][1], // column 1
        m[0][2], m[1][2], m[2][2], // column 2
    ]
}

/// Validates Pass 2 crop geometry (`source_height >= source_width * 2160 / 3088`).
pub fn validate_pass2_source_geometry(src_w: usize, src_h: usize) -> Result<(), String> {
    let crop_h = (src_w as f64) * (2160.0 / 3088.0);
    if (src_h as f64) < crop_h {
        return Err(format!(
            "Pass 2 source geometry invalid: src_h ({src_h}) < src_w * 2160/3088 ({crop_h:.2})"
        ));
    }
    Ok(())
}

/// Computes Pass 3 tight P010 SSBO size (`width * height * 3` bytes) and validates even dimensions.
pub fn compute_p010_byte_size(width: usize, height: usize) -> Result<usize, String> {
    if width == 0 || height == 0 || (width % 2 != 0) || (height % 2 != 0) {
        return Err(format!(
            "Pass 3 P010 requires positive even dimensions, got {width}x{height}"
        ));
    }
    width
        .checked_mul(height)
        .and_then(|px| px.checked_mul(3))
        .ok_or_else(|| format!("P010 byte size overflow for {width}x{height}"))
}

/// Generates a reproducible 4096x3072 RGGB 16-bit Bayer frame with known black=64 and white=4095.
/// Raster parity: (0,0)=R, (1,0)=Gr, (0,1)=Gb, (1,1)=B.
pub fn generate_synthetic_bayer_u16(width: usize, height: usize) -> Vec<u16> {
    let mut out = vec![0u16; width * height];
    let mut state = SYNTHETIC_SEED;
    let range = SYNTHETIC_WHITE_LEVEL - SYNTHETIC_BLACK_LEVEL;

    // Color chart strip values (linear camera RGB, spanning deep shadows through 0.18 mid-gray to highlights)
    const PATCHES: [[f32; 3]; 8] = [
        [0.01, 0.01, 0.01], // deep shadow
        [0.18, 0.18, 0.18], // 18% middle gray
        [0.90, 0.90, 0.90], // diffuse white
        [0.65, 0.12, 0.10], // red swatch
        [0.14, 0.58, 0.16], // green swatch
        [0.10, 0.18, 0.68], // blue swatch
        [0.72, 0.56, 0.12], // amber/skin swatch
        [0.12, 0.60, 0.62], // cyan swatch
    ];

    for y in 0..height {
        let ny = y as f32 / (height.saturating_sub(1).max(1) as f32);
        let row_off = y * width;
        let y_par = y & 1;
        for x in 0..width {
            // Deterministic xorshift32 micro-dither (+/- 2 LSBs)
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            let dither = ((state & 3) as f32) - 1.5;

            let nx = x as f32 / (width.saturating_sub(1).max(1) as f32);
            let rgb = if ny < 0.33 {
                // Smooth exponential dynamic-range gradient ramp across 12-bit code range
                let luma = 0.002 + 0.998 * nx * nx;
                [luma, luma, luma]
            } else if ny < 0.67 {
                // 8-patch color checker
                let idx = ((nx * 8.0) as usize).min(7);
                PATCHES[idx]
            } else {
                // High-frequency spatial bar pattern to stress Malvar-He-Cutler & Catmull-Rom
                let bar = if ((x / 4) ^ (y / 4)) & 1 == 0 {
                    0.75
                } else {
                    0.06
                };
                let tint = 0.25 + 0.5 * nx;
                [bar * tint, bar * 0.6, bar * (1.25 - tint)]
            };

            let x_par = x & 1;
            let val_lin = match (x_par, y_par) {
                (0, 0) => rgb[0], // R
                (1, 0) => rgb[1], // Gr
                (0, 1) => rgb[1], // Gb
                _ => rgb[2],      // B
            };
            let code = (SYNTHETIC_BLACK_LEVEL + val_lin * range + dither)
                .clamp(SYNTHETIC_BLACK_LEVEL, SYNTHETIC_WHITE_LEVEL)
                .round() as u16;
            out[row_off + x] = code;
        }
    }
    out
}

/// Generates a 17x13 RGBA32F radial lens shading gain texture (gains 1.0 at center to ~1.22 at corners).
pub fn generate_lens_shading_table() -> (usize, usize, Vec<f32>) {
    let w = 17usize;
    let h = 13usize;
    let mut data = Vec::with_capacity(w * h * 4);
    for y in 0..h {
        let dy = (y as f32 / (h - 1) as f32) * 2.0 - 1.0;
        for x in 0..w {
            let dx = (x as f32 / (w - 1) as f32) * 2.0 - 1.0;
            let r2 = (dx * dx + dy * dy).min(2.0);
            let gain_r = 1.0 + 0.11 * r2;
            let gain_g = 1.0 + 0.10 * r2;
            let gain_b = 1.0 + 0.12 * r2;
            data.extend_from_slice(&[gain_r, gain_g, gain_b, 1.0]);
        }
    }
    (w, h, data)
}

#[cfg(target_os = "android")]
mod android_impl {
    use super::*;
    use crate::gl_ffi::*;
    use std::ffi::{CStr, CString};
    use std::thread::ThreadId;
    use std::time::Instant;

    pub struct GpuRunner {
        owner_thread: ThreadId,
        path: i32,
        src_width: i32,
        src_height: i32,
        out_width: i32,
        out_height: i32,
        display: EGLDisplay,
        context: EGLContext,
        egl_surface: EGLSurface,
        native_window: *mut ANativeWindow,
        egl_presentation_time: Option<PFNEGLPRESENTATIONTIMEANDROIDPROC>,

        vao: GLuint,
        raw_tex: GLuint,
        lens_tex: GLuint,

        pass1_prog: GLuint,
        pass1_tex: GLuint,
        pass1_fbo: GLuint,
        u_p1_exposure_stops: GLint,

        pass2_prog: GLuint,
        pass2_tex: GLuint,
        pass2_fbo: GLuint,
        u_p2_output_size: GLint,

        pass3_prog: GLuint,
        p010_ssbo: GLuint,
        p010_bytes: usize,
        has_rendered: bool,
    }

    impl Drop for GpuRunner {
        fn drop(&mut self) {
            unsafe {
                // Only issue GL calls if our context can be made current on this thread.
                if !self.display.is_null() && !self.context.is_null() {
                    let made_current = if !self.egl_surface.is_null() {
                        eglMakeCurrent(self.display, self.egl_surface, self.egl_surface, self.context)
                            == EGL_TRUE
                    } else {
                        false
                    };
                    if made_current {
                        if self.p010_ssbo != 0 {
                            glDeleteBuffers(1, &self.p010_ssbo);
                        }
                        if self.pass3_prog != 0 {
                            glDeleteProgram(self.pass3_prog);
                        }
                        if self.pass2_fbo != 0 {
                            glDeleteFramebuffers(1, &self.pass2_fbo);
                        }
                        if self.pass2_tex != 0 {
                            glDeleteTextures(1, &self.pass2_tex);
                        }
                        if self.pass2_prog != 0 {
                            glDeleteProgram(self.pass2_prog);
                        }
                        if self.pass1_fbo != 0 {
                            glDeleteFramebuffers(1, &self.pass1_fbo);
                        }
                        if self.pass1_tex != 0 {
                            glDeleteTextures(1, &self.pass1_tex);
                        }
                        if self.pass1_prog != 0 {
                            glDeleteProgram(self.pass1_prog);
                        }
                        if self.lens_tex != 0 {
                            glDeleteTextures(1, &self.lens_tex);
                        }
                        if self.raw_tex != 0 {
                            glDeleteTextures(1, &self.raw_tex);
                        }
                        if self.vao != 0 {
                            glDeleteVertexArrays(1, &self.vao);
                        }
                    }
                    let _ = eglMakeCurrent(
                        self.display,
                        EGL_NO_SURFACE,
                        EGL_NO_SURFACE,
                        EGL_NO_CONTEXT,
                    );
                }
                if !self.display.is_null() && !self.egl_surface.is_null() {
                    let _ = eglDestroySurface(self.display, self.egl_surface);
                }
                if !self.display.is_null() && !self.context.is_null() {
                    let _ = eglDestroyContext(self.display, self.context);
                }
                let _ = eglReleaseThread();
                // Release ANativeWindow AFTER destroying its EGLSurface.
                if !self.native_window.is_null() {
                    ANativeWindow_release(self.native_window);
                    self.native_window = std::ptr::null_mut();
                }
            }
        }
    }

    unsafe fn gl_string(name: GLenum) -> String {
        let p = glGetString(name);
        if p.is_null() {
            String::from("<null>")
        } else {
            CStr::from_ptr(p as *const std::ffi::c_char)
                .to_string_lossy()
                .into_owned()
        }
    }

    unsafe fn has_gl_extension(ext_name: &str) -> bool {
        let mut count: GLint = 0;
        glGetIntegerv(GL_NUM_EXTENSIONS, &mut count);
        if count > 0 {
            for i in 0..(count as GLuint) {
                let p = glGetStringi(GL_EXTENSIONS, i);
                if !p.is_null() {
                    if CStr::from_ptr(p as *const std::ffi::c_char).to_string_lossy() == ext_name {
                        return true;
                    }
                }
            }
        }
        false
    }

    unsafe fn check_gl_error(stage: &str) -> Result<(), JniError> {
        let err = glGetError();
        if err != GL_NO_ERROR {
            return Err(JniError::IllegalState(format!(
                "OpenGL ES error 0x{err:04X} at {stage}"
            )));
        }
        Ok(())
    }

    unsafe fn clear_gl_errors() {
        for _ in 0..16 {
            if glGetError() == GL_NO_ERROR {
                break;
            }
        }
    }

    unsafe fn compile_shader(shader_type: GLenum, src: &str, label: &str) -> Result<GLuint, JniError> {
        let shader = glCreateShader(shader_type);
        if shader == 0 {
            return Err(JniError::IllegalState(format!(
                "glCreateShader failed for {label}"
            )));
        }
        let ptr = src.as_ptr() as *const GLchar;
        let len = src.len() as GLint;
        glShaderSource(shader, 1, &ptr, &len);
        glCompileShader(shader);

        let mut status: GLint = 0;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &mut status);
        if status == 0 {
            let mut log_len: GLint = 0;
            glGetShaderiv(shader, GL_INFO_LOG_LENGTH, &mut log_len);
            let mut buf = vec![0u8; (log_len.max(1)) as usize];
            let mut written: GLsizei = 0;
            glGetShaderInfoLog(
                shader,
                buf.len() as GLsizei,
                &mut written,
                buf.as_mut_ptr() as *mut GLchar,
            );
            glDeleteShader(shader);
            let msg = String::from_utf8_lossy(&buf[..(written.max(0) as usize)]);
            return Err(JniError::IllegalState(format!(
                "Shader compile failed ({label}): {msg}"
            )));
        }
        Ok(shader)
    }

    unsafe fn link_graphics_program(
        vert_src: &str,
        frag_src: &str,
        label: &str,
    ) -> Result<GLuint, JniError> {
        let vs = compile_shader(GL_VERTEX_SHADER, vert_src, &format!("{label}_vert"))?;
        let fs = match compile_shader(GL_FRAGMENT_SHADER, frag_src, &format!("{label}_frag")) {
            Ok(s) => s,
            Err(e) => {
                glDeleteShader(vs);
                return Err(e);
            }
        };
        let prog = glCreateProgram();
        if prog == 0 {
            glDeleteShader(vs);
            glDeleteShader(fs);
            return Err(JniError::IllegalState(format!(
                "glCreateProgram failed for {label}"
            )));
        }
        glAttachShader(prog, vs);
        glAttachShader(prog, fs);
        glLinkProgram(prog);
        glDeleteShader(vs);
        glDeleteShader(fs);

        let mut status: GLint = 0;
        glGetProgramiv(prog, GL_LINK_STATUS, &mut status);
        if status == 0 {
            let mut log_len: GLint = 0;
            glGetProgramiv(prog, GL_INFO_LOG_LENGTH, &mut log_len);
            let mut buf = vec![0u8; (log_len.max(1)) as usize];
            let mut written: GLsizei = 0;
            glGetProgramInfoLog(
                prog,
                buf.len() as GLsizei,
                &mut written,
                buf.as_mut_ptr() as *mut GLchar,
            );
            glDeleteProgram(prog);
            let msg = String::from_utf8_lossy(&buf[..(written.max(0) as usize)]);
            return Err(JniError::IllegalState(format!(
                "Program link failed ({label}): {msg}"
            )));
        }
        Ok(prog)
    }

    unsafe fn link_compute_program(comp_src: &str, label: &str) -> Result<GLuint, JniError> {
        let cs = compile_shader(GL_COMPUTE_SHADER, comp_src, label)?;
        let prog = glCreateProgram();
        if prog == 0 {
            glDeleteShader(cs);
            return Err(JniError::IllegalState(format!(
                "glCreateProgram failed for {label}"
            )));
        }
        glAttachShader(prog, cs);
        glLinkProgram(prog);
        glDeleteShader(cs);

        let mut status: GLint = 0;
        glGetProgramiv(prog, GL_LINK_STATUS, &mut status);
        if status == 0 {
            let mut log_len: GLint = 0;
            glGetProgramiv(prog, GL_INFO_LOG_LENGTH, &mut log_len);
            let mut buf = vec![0u8; (log_len.max(1)) as usize];
            let mut written: GLsizei = 0;
            glGetProgramInfoLog(
                prog,
                buf.len() as GLsizei,
                &mut written,
                buf.as_mut_ptr() as *mut GLchar,
            );
            glDeleteProgram(prog);
            let msg = String::from_utf8_lossy(&buf[..(written.max(0) as usize)]);
            return Err(JniError::IllegalState(format!(
                "Compute program link failed ({label}): {msg}"
            )));
        }
        Ok(prog)
    }

    unsafe fn uniform_loc(prog: GLuint, name: &str) -> GLint {
        let c = CString::new(name).expect("uniform name contains NUL");
        glGetUniformLocation(prog, c.as_ptr())
    }

    unsafe fn choose_10bit_window_config(display: EGLDisplay) -> Result<EGLConfig, JniError> {
        let attribs_recordable: [EGLint; 19] = [
            EGL_RENDERABLE_TYPE,
            EGL_OPENGL_ES3_BIT,
            EGL_SURFACE_TYPE,
            EGL_WINDOW_BIT,
            EGL_RED_SIZE,
            10,
            EGL_GREEN_SIZE,
            10,
            EGL_BLUE_SIZE,
            10,
            EGL_ALPHA_SIZE,
            2,
            EGL_DEPTH_SIZE,
            0,
            EGL_STENCIL_SIZE,
            0,
            EGL_RECORDABLE_ANDROID,
            1,
            EGL_NONE,
        ];
        let attribs_plain: [EGLint; 17] = [
            EGL_RENDERABLE_TYPE,
            EGL_OPENGL_ES3_BIT,
            EGL_SURFACE_TYPE,
            EGL_WINDOW_BIT,
            EGL_RED_SIZE,
            10,
            EGL_GREEN_SIZE,
            10,
            EGL_BLUE_SIZE,
            10,
            EGL_ALPHA_SIZE,
            2,
            EGL_DEPTH_SIZE,
            0,
            EGL_STENCIL_SIZE,
            0,
            EGL_NONE,
        ];

        for attribs in [attribs_recordable.as_slice(), attribs_plain.as_slice()] {
            let mut configs = [std::ptr::null_mut(); 64];
            let mut num_configs: EGLint = 0;
            if eglChooseConfig(
                display,
                attribs.as_ptr(),
                configs.as_mut_ptr(),
                configs.len() as EGLint,
                &mut num_configs,
            ) == EGL_TRUE
                && num_configs > 0
            {
                for &cfg in &configs[..(num_configs as usize).min(configs.len())] {
                    let (mut r, mut g, mut b, mut a) = (0, 0, 0, 0);
                    let _ = eglGetConfigAttrib(display, cfg, EGL_RED_SIZE, &mut r);
                    let _ = eglGetConfigAttrib(display, cfg, EGL_GREEN_SIZE, &mut g);
                    let _ = eglGetConfigAttrib(display, cfg, EGL_BLUE_SIZE, &mut b);
                    let _ = eglGetConfigAttrib(display, cfg, EGL_ALPHA_SIZE, &mut a);
                    if r == 10 && g == 10 && b == 10 && a == 2 {
                        return Ok(cfg);
                    }
                }
            }
        }
        Err(JniError::IllegalState(
            "No EGL 10-bit R10G10B10A2 window config available for Path 0 (8-bit fallback forbidden by spec)"
                .into(),
        ))
    }

    unsafe fn choose_pbuffer_config(display: EGLDisplay) -> Result<EGLConfig, JniError> {
        let attribs: [EGLint; 13] = [
            EGL_RENDERABLE_TYPE,
            EGL_OPENGL_ES3_BIT,
            EGL_SURFACE_TYPE,
            EGL_PBUFFER_BIT,
            EGL_RED_SIZE,
            8,
            EGL_GREEN_SIZE,
            8,
            EGL_BLUE_SIZE,
            8,
            EGL_ALPHA_SIZE,
            8,
            EGL_NONE,
        ];
        let mut cfg: EGLConfig = std::ptr::null_mut();
        let mut num_configs: EGLint = 0;
        if eglChooseConfig(display, attribs.as_ptr(), &mut cfg, 1, &mut num_configs) != EGL_TRUE
            || num_configs < 1
            || cfg.is_null()
        {
            return Err(JniError::IllegalState(format!(
                "No EGL ES3 Pbuffer config found (eglGetError=0x{:04X})",
                eglGetError()
            )));
        }
        Ok(cfg)
    }

    impl GpuRunner {
        pub unsafe fn create(
            env: *mut JNIEnv,
            surface_obj: jobject,
            width: i32,
            height: i32,
            path: i32,
        ) -> Result<Self, JniError> {
            if surface_obj.is_null() {
                return Err(JniError::IllegalArgument(
                    "Surface must be non-null for createGpuRunner".into(),
                ));
            }
            if width <= 0 || height <= 0 {
                return Err(JniError::IllegalArgument(format!(
                    "Invalid output dimensions {width}x{height}"
                )));
            }
            if path != 0 && path != 1 {
                return Err(JniError::IllegalArgument(format!(
                    "Invalid path {path}; expected 0 (surface) or 1 (P010 offscreen)"
                )));
            }
            validate_pass2_source_geometry(SYNTHETIC_WIDTH, SYNTHETIC_HEIGHT)
                .map_err(JniError::IllegalArgument)?;

            let p010_bytes = if path == 1 {
                compute_p010_byte_size(width as usize, height as usize)
                    .map_err(JniError::IllegalArgument)?
            } else {
                0
            };

            let display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
            if display == EGL_NO_DISPLAY {
                return Err(JniError::IllegalState(format!(
                    "eglGetDisplay failed (0x{:04X})",
                    eglGetError()
                )));
            }
            let (mut major, mut minor) = (0, 0);
            if eglInitialize(display, &mut major, &mut minor) != EGL_TRUE {
                return Err(JniError::IllegalState(format!(
                    "eglInitialize failed (0x{:04X})",
                    eglGetError()
                )));
            }

            let mut runner = Self {
                owner_thread: std::thread::current().id(),
                path,
                src_width: SYNTHETIC_WIDTH as i32,
                src_height: SYNTHETIC_HEIGHT as i32,
                out_width: width,
                out_height: height,
                display,
                context: EGL_NO_CONTEXT,
                egl_surface: EGL_NO_SURFACE,
                native_window: std::ptr::null_mut(),
                egl_presentation_time: None,
                vao: 0,
                raw_tex: 0,
                lens_tex: 0,
                pass1_prog: 0,
                pass1_tex: 0,
                pass1_fbo: 0,
                u_p1_exposure_stops: -1,
                pass2_prog: 0,
                pass2_tex: 0,
                pass2_fbo: 0,
                u_p2_output_size: -1,
                pass3_prog: 0,
                p010_ssbo: 0,
                p010_bytes,
                has_rendered: false,
            };

            let config = if path == 0 {
                let win = ANativeWindow_fromSurface(env, surface_obj);
                if win.is_null() {
                    return Err(JniError::IllegalArgument(
                        "ANativeWindow_fromSurface returned null".into(),
                    ));
                }
                runner.native_window = win;
                choose_10bit_window_config(display)?
            } else {
                choose_pbuffer_config(display)?
            };

            let ctx_attribs: [EGLint; 5] = [
                EGL_CONTEXT_MAJOR_VERSION,
                3,
                EGL_CONTEXT_MINOR_VERSION,
                1,
                EGL_NONE,
            ];
            let ctx = eglCreateContext(display, config, EGL_NO_CONTEXT, ctx_attribs.as_ptr());
            if ctx == EGL_NO_CONTEXT {
                return Err(JniError::IllegalState(format!(
                    "eglCreateContext (GLES 3.1) failed (0x{:04X})",
                    eglGetError()
                )));
            }
            runner.context = ctx;

            let surf = if path == 0 {
                let surf_attribs: [EGLint; 1] = [EGL_NONE];
                eglCreateWindowSurface(display, config, runner.native_window, surf_attribs.as_ptr())
            } else {
                let pbuf_attribs: [EGLint; 5] = [EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE];
                eglCreatePbufferSurface(display, config, pbuf_attribs.as_ptr())
            };
            if surf == EGL_NO_SURFACE {
                return Err(JniError::IllegalState(format!(
                    "EGL surface creation failed for path {path} (0x{:04X})",
                    eglGetError()
                )));
            }
            runner.egl_surface = surf;

            if eglMakeCurrent(display, surf, surf, ctx) != EGL_TRUE {
                return Err(JniError::IllegalState(format!(
                    "eglMakeCurrent failed (0x{:04X})",
                    eglGetError()
                )));
            }

            if path == 0 {
                let proc_name = CString::new("eglPresentationTimeANDROID").unwrap();
                let proc_ptr = eglGetProcAddress(proc_name.as_ptr());
                if !proc_ptr.is_null() {
                    runner.egl_presentation_time = Some(std::mem::transmute::<
                        *const std::ffi::c_void,
                        PFNEGLPRESENTATIONTIMEANDROIDPROC,
                    >(proc_ptr));
                }
            }

            clear_gl_errors();
            glDisable(GL_DEPTH_TEST);
            glDisable(GL_BLEND);
            glDisable(GL_CULL_FACE);
            glDisable(GL_DITHER);

            // Check GLES 3.1 + RGBA16F renderability before allocating FBOs.
            let gl_ver = gl_string(GL_VERSION);
            let has_rgba16f_render = has_gl_extension("GL_EXT_color_buffer_float")
                || has_gl_extension("GL_EXT_color_buffer_half_float")
                || gl_ver.contains("3.2");
            if !has_rgba16f_render {
                return Err(JniError::IllegalState(format!(
                    "GL_RGBA16F render target not advertised (GL_VERSION={gl_ver}, missing GL_EXT_color_buffer_float/half_float)"
                )));
            }

            if path == 1 {
                let mut max_ssbo: GLint = 0;
                glGetIntegerv(GL_MAX_SHADER_STORAGE_BLOCK_SIZE, &mut max_ssbo);
                if (max_ssbo as usize) < p010_bytes {
                    return Err(JniError::IllegalState(format!(
                        "GL_MAX_SHADER_STORAGE_BLOCK_SIZE ({max_ssbo}) < required P010 bytes ({p010_bytes})"
                    )));
                }
                let mut max_invocations: GLint = 0;
                glGetIntegerv(GL_MAX_COMPUTE_WORK_GROUP_INVOCATIONS, &mut max_invocations);
                if max_invocations < 256 {
                    return Err(JniError::IllegalState(format!(
                        "GL_MAX_COMPUTE_WORK_GROUP_INVOCATIONS ({max_invocations}) < 256"
                    )));
                }
                let mut max_gx: GLint = 0;
                let mut max_gy: GLint = 0;
                glGetIntegeri_v(GL_MAX_COMPUTE_WORK_GROUP_COUNT, 0, &mut max_gx);
                glGetIntegeri_v(GL_MAX_COMPUTE_WORK_GROUP_COUNT, 1, &mut max_gy);
                let need_gx = (width + 31) / 32;
                let need_gy = (height + 31) / 32;
                if max_gx < need_gx || max_gy < need_gy {
                    return Err(JniError::IllegalState(format!(
                        "Compute workgroup limit ({max_gx}x{max_gy}) < required ({need_gx}x{need_gy})"
                    )));
                }
            }

            // VAO for fullscreen triangle
            glGenVertexArrays(1, &mut runner.vao);
            glBindVertexArray(runner.vao);

            // Compile & link shaders from Phase 1 sources
            runner.pass1_prog =
                link_graphics_program(FULLSCREEN_VERT_SRC, PASS1_FRAG_SRC, "pass1_demosaic_logc4")?;
            runner.pass2_prog =
                link_graphics_program(FULLSCREEN_VERT_SRC, PASS2_FRAG_SRC, "pass2_crop_bicubic")?;
            if path == 1 {
                runner.pass3_prog = link_compute_program(PASS3_COMP_SRC, "pass3_pack_p010")?;
            }

            // Synthetic 4096x3072 RGGB GL_R16UI Bayer texture
            let bayer = generate_synthetic_bayer_u16(SYNTHETIC_WIDTH, SYNTHETIC_HEIGHT);
            glGenTextures(1, &mut runner.raw_tex);
            glBindTexture(GL_TEXTURE_2D, runner.raw_tex);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 2);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(
                GL_TEXTURE_2D,
                0,
                GL_R16UI as GLint,
                runner.src_width,
                runner.src_height,
                0,
                GL_RED_INTEGER,
                GL_UNSIGNED_SHORT,
                bayer.as_ptr() as *const std::ffi::c_void,
            );
            check_gl_error("upload synthetic GL_R16UI Bayer texture")?;

            // Lens shading RGBA16F texture (linear filtering is core in GLES 3.0+ for RGBA16F)
            let (ls_w, ls_h, ls_data) = generate_lens_shading_table();
            glGenTextures(1, &mut runner.lens_tex);
            glBindTexture(GL_TEXTURE_2D, runner.lens_tex);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(
                GL_TEXTURE_2D,
                0,
                GL_RGBA16F as GLint,
                ls_w as GLsizei,
                ls_h as GLsizei,
                0,
                GL_RGBA,
                GL_FLOAT,
                ls_data.as_ptr() as *const std::ffi::c_void,
            );
            check_gl_error("upload RGBA16F lens shading texture")?;

            // Pass 1 FBO + RGBA16F texture (4096x3072)
            glGenTextures(1, &mut runner.pass1_tex);
            glBindTexture(GL_TEXTURE_2D, runner.pass1_tex);
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA16F, runner.src_width, runner.src_height);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            check_gl_error("allocate pass1 RGBA16F texture")?;

            glGenFramebuffers(1, &mut runner.pass1_fbo);
            glBindFramebuffer(GL_FRAMEBUFFER, runner.pass1_fbo);
            glFramebufferTexture2D(
                GL_FRAMEBUFFER,
                GL_COLOR_ATTACHMENT0,
                GL_TEXTURE_2D,
                runner.pass1_tex,
                0,
            );
            let fbo1_status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            if fbo1_status != GL_FRAMEBUFFER_COMPLETE {
                return Err(JniError::IllegalState(format!(
                    "Pass 1 RGBA16F FBO incomplete: 0x{fbo1_status:04X}"
                )));
            }

            // Static Pass 1 uniforms (explicitly transposing row-major ForwardMatrixD50 to GL column-major)
            glUseProgram(runner.pass1_prog);
            glUniform1i(uniform_loc(runner.pass1_prog, "uRawTex"), 0);
            glUniform1i(uniform_loc(runner.pass1_prog, "uLensShading"), 1);
            glUniform1i(uniform_loc(runner.pass1_prog, "uUseLensShading"), 1);
            glUniform1i(uniform_loc(runner.pass1_prog, "uCfaPattern"), 0);
            glUniform4f(
                uniform_loc(runner.pass1_prog, "uBlackLevel"),
                SYNTHETIC_BLACK_LEVEL,
                SYNTHETIC_BLACK_LEVEL,
                SYNTHETIC_BLACK_LEVEL,
                SYNTHETIC_BLACK_LEVEL,
            );
            glUniform1f(
                uniform_loc(runner.pass1_prog, "uWhiteLevel"),
                SYNTHETIC_WHITE_LEVEL,
            );
            glUniform3f(uniform_loc(runner.pass1_prog, "uWbGains"), 1.0, 1.0, 1.0);
            let col_major = row_major_to_col_major(FORWARD_MATRIX_D50_ROW_MAJOR);
            glUniformMatrix3fv(
                uniform_loc(runner.pass1_prog, "uForwardMatrixD50"),
                1,
                GL_FALSE,
                col_major.as_ptr(),
            );
            runner.u_p1_exposure_stops = uniform_loc(runner.pass1_prog, "uExposureStops");
            glUniform1f(runner.u_p1_exposure_stops, 0.0);

            // Static Pass 2 uniforms
            glUseProgram(runner.pass2_prog);
            glUniform1i(uniform_loc(runner.pass2_prog, "uLogC4Tex"), 0);
            runner.u_p2_output_size = uniform_loc(runner.pass2_prog, "uOutputSize");
            glUniform2f(runner.u_p2_output_size, width as f32, height as f32);

            // Path 1 resources: Pass 2 RGBA16F offscreen FBO + Pass 3 P010 SSBO
            if path == 1 {
                glGenTextures(1, &mut runner.pass2_tex);
                glBindTexture(GL_TEXTURE_2D, runner.pass2_tex);
                glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA16F, width, height);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                check_gl_error("allocate pass2 RGBA16F texture")?;

                glGenFramebuffers(1, &mut runner.pass2_fbo);
                glBindFramebuffer(GL_FRAMEBUFFER, runner.pass2_fbo);
                glFramebufferTexture2D(
                    GL_FRAMEBUFFER,
                    GL_COLOR_ATTACHMENT0,
                    GL_TEXTURE_2D,
                    runner.pass2_tex,
                    0,
                );
                let fbo2_status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
                if fbo2_status != GL_FRAMEBUFFER_COMPLETE {
                    return Err(JniError::IllegalState(format!(
                        "Pass 2 RGBA16F FBO incomplete: 0x{fbo2_status:04X}"
                    )));
                }

                glUseProgram(runner.pass3_prog);
                glUniform1i(uniform_loc(runner.pass3_prog, "uLogC4Tex"), 0);

                glGenBuffers(1, &mut runner.p010_ssbo);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, runner.p010_ssbo);
                glBufferData(
                    GL_SHADER_STORAGE_BUFFER,
                    p010_bytes as GLsizeiptr,
                    std::ptr::null(),
                    GL_DYNAMIC_READ,
                );
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
                check_gl_error("allocate P010 SSBO")?;
            }

            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            check_gl_error("createGpuRunner finalization")?;

            Ok(runner)
        }

        fn ensure_owner_thread(&self) -> Result<(), JniError> {
            if std::thread::current().id() != self.owner_thread {
                return Err(JniError::IllegalState(
                    "EGL GpuRunner called from non-owning thread".into(),
                ));
            }
            Ok(())
        }

        pub unsafe fn render_frame(
            &mut self,
            frame_index: i64,
            presentation_ns: i64,
        ) -> Result<i64, JniError> {
            self.ensure_owner_thread()?;
            clear_gl_errors();

            let t0 = Instant::now();

            // Gentle deterministic exposure sweep (-0.25 to +0.25 stops over 192 frames)
            // so the HEVC encoder receives genuine frame-to-frame 10-bit signal changes.
            let phase = (frame_index.rem_euclid(192)) as f32 / 191.0;
            let exposure_stops = -0.25 + 0.50 * phase;

            glBindVertexArray(self.vao);

            // Pass 1: Malvar-He-Cutler demosaic + D50->D65->AWG4 + ARRI LogC4 -> 4096x3072 RGBA16F
            glBindFramebuffer(GL_FRAMEBUFFER, self.pass1_fbo);
            glViewport(0, 0, self.src_width, self.src_height);
            glUseProgram(self.pass1_prog);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, self.raw_tex);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, self.lens_tex);
            glUniform1f(self.u_p1_exposure_stops, exposure_stops);
            glDrawArrays(GL_TRIANGLES, 0, 3);

            // Pass 2: 16-tap Catmull-Rom crop/scale -> out_width x out_height
            let pass2_target = if self.path == 0 { 0 } else { self.pass2_fbo };
            glBindFramebuffer(GL_FRAMEBUFFER, pass2_target);
            glViewport(0, 0, self.out_width, self.out_height);
            glUseProgram(self.pass2_prog);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, self.pass1_tex);
            glUniform2f(
                self.u_p2_output_size,
                self.out_width as f32,
                self.out_height as f32,
            );
            glDrawArrays(GL_TRIANGLES, 0, 3);

            // Pass 3 (Path 1 only): BT.2020 full-range 10-bit P010 compute pack into SSBO
            if self.path == 1 {
                glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT | GL_FRAMEBUFFER_BARRIER_BIT);
                glUseProgram(self.pass3_prog);
                glActiveTexture(GL_TEXTURE0);
                glBindTexture(GL_TEXTURE_2D, self.pass2_tex);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, self.p010_ssbo);
                let gx = ((self.out_width + 31) / 32) as GLuint;
                let gy = ((self.out_height + 31) / 32) as GLuint;
                glDispatchCompute(gx, gy, 1);
                glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
            }

            // Conservative GPU completion timing using GLES 3.1 fence + monotonic clock.
            let sync = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if sync.is_null() {
                return Err(JniError::IllegalState(format!(
                    "glFenceSync returned null (glGetError=0x{:04X})",
                    glGetError()
                )));
            }
            let wait_res = glClientWaitSync(sync, GL_SYNC_FLUSH_COMMANDS_BIT, 5_000_000_000);
            glDeleteSync(sync);
            if wait_res != GL_ALREADY_SIGNALED && wait_res != GL_CONDITION_SATISFIED {
                return Err(JniError::IllegalState(format!(
                    "glClientWaitSync failed/timed out: 0x{wait_res:04X}"
                )));
            }

            let elapsed_ns = t0.elapsed().as_nanos().min(i64::MAX as u128) as i64;
            check_gl_error("renderGpuFrame")?;

            // Path 0: set EGL presentation time and swap to encoder input Surface.
            if self.path == 0 {
                if let Some(set_pts) = self.egl_presentation_time {
                    let _ = set_pts(self.display, self.egl_surface, presentation_ns);
                }
                if eglSwapBuffers(self.display, self.egl_surface) != EGL_TRUE {
                    return Err(JniError::IllegalState(format!(
                        "eglSwapBuffers failed on frame {frame_index} (eglGetError=0x{:04X})",
                        eglGetError()
                    )));
                }
            }

            self.has_rendered = true;
            Ok(elapsed_ns)
        }

        pub unsafe fn copy_p010(&self, dest: &mut [u8]) -> Result<usize, JniError> {
            self.ensure_owner_thread()?;
            if self.path != 1 {
                return Err(JniError::IllegalArgument(
                    "copyP010 is only valid for path 1 (P010 offscreen)".into(),
                ));
            }
            if !self.has_rendered {
                return Err(JniError::IllegalState(
                    "copyP010 called before any frame was rendered".into(),
                ));
            }
            if dest.len() < self.p010_bytes {
                return Err(JniError::IllegalArgument(format!(
                    "Destination buffer ({}) smaller than required P010 size ({})",
                    dest.len(),
                    self.p010_bytes
                )));
            }
            clear_gl_errors();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, self.p010_ssbo);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
            let ptr = glMapBufferRange(
                GL_SHADER_STORAGE_BUFFER,
                0,
                self.p010_bytes as GLsizeiptr,
                GL_MAP_READ_BIT,
            );
            if ptr.is_null() {
                let err = glGetError();
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
                return Err(JniError::IllegalState(format!(
                    "glMapBufferRange returned null (glGetError=0x{err:04X})"
                )));
            }
            std::ptr::copy_nonoverlapping(ptr as *const u8, dest.as_mut_ptr(), self.p010_bytes);
            let unmapped = glUnmapBuffer(GL_SHADER_STORAGE_BUFFER);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
            if unmapped != GL_TRUE {
                return Err(JniError::IllegalState(
                    "glUnmapBuffer returned GL_FALSE (buffer data corrupted)".into(),
                ));
            }
            check_gl_error("copyP010")?;
            Ok(self.p010_bytes)
        }
    }
}

#[cfg(not(target_os = "android"))]
mod host_stub {
    use super::*;

    pub struct GpuRunner;

    impl GpuRunner {
        pub unsafe fn create(
            _env: *mut JNIEnv,
            _surface_obj: jobject,
            _width: i32,
            _height: i32,
            _path: i32,
        ) -> Result<Self, JniError> {
            Err(JniError::IllegalState(
                "EGL/GLES 3.1 runner is only available on Android targets".into(),
            ))
        }

        pub unsafe fn render_frame(
            &mut self,
            _frame_index: i64,
            _presentation_ns: i64,
        ) -> Result<i64, JniError> {
            Err(JniError::IllegalState(
                "EGL/GLES 3.1 runner is only available on Android targets".into(),
            ))
        }

        pub unsafe fn copy_p010(&self, _dest: &mut [u8]) -> Result<usize, JniError> {
            Err(JniError::IllegalState(
                "EGL/GLES 3.1 runner is only available on Android targets".into(),
            ))
        }
    }
}

#[cfg(target_os = "android")]
pub use android_impl::GpuRunner;
#[cfg(not(target_os = "android"))]
pub use host_stub::GpuRunner;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shaders_embedded_and_valid_headers() {
        assert!(PASS1_FRAG_SRC.starts_with("#version 310 es"));
        assert!(PASS1_FRAG_SRC.contains("uForwardMatrixD50"));
        assert!(PASS2_FRAG_SRC.starts_with("#version 310 es"));
        assert!(PASS2_FRAG_SRC.contains("uOutputSize"));
        assert!(PASS3_COMP_SRC.starts_with("#version 310 es"));
        assert!(PASS3_COMP_SRC.contains("layout(local_size_x=16, local_size_y=16) in;"));
    }

    #[test]
    fn forward_matrix_transpose_and_neutral_gray() {
        let col = row_major_to_col_major(FORWARD_MATRIX_D50_ROW_MAJOR);
        assert_eq!(col[0], FORWARD_MATRIX_D50_ROW_MAJOR[0][0]);
        assert_eq!(col[1], FORWARD_MATRIX_D50_ROW_MAJOR[1][0]);
        assert_eq!(col[2], FORWARD_MATRIX_D50_ROW_MAJOR[2][0]);
        assert_eq!(col[3], FORWARD_MATRIX_D50_ROW_MAJOR[0][1]);
        assert_eq!(col[8], FORWARD_MATRIX_D50_ROW_MAJOR[2][2]);

        let m64 = FORWARD_MATRIX_D50_ROW_MAJOR.map(|r| r.map(f64::from));
        let logc = color_science::camera_rgb_to_logc4([0.18, 0.18, 0.18], m64, [1.0, 1.0, 1.0], 0.0);
        for c in logc {
            assert!((c - 0.278395).abs() < 1e-3, "unexpected logc4 midgray {c}");
        }
    }

    #[test]
    fn synthetic_bayer_geometry_and_raw_audit() {
        validate_pass2_source_geometry(SYNTHETIC_WIDTH, SYNTHETIC_HEIGHT).unwrap();
        assert!(validate_pass2_source_geometry(3088, 2000).is_err());
        assert_eq!(compute_p010_byte_size(3088, 2160).unwrap(), 3088 * 2160 * 3);
        assert!(compute_p010_byte_size(3087, 2160).is_err());

        let frame = generate_synthetic_bayer_u16(128, 96);
        assert_eq!(frame.len(), 128 * 96);
        let bytes: Vec<u8> = frame.iter().flat_map(|v| v.to_le_bytes()).collect();
        let audit = bench_engine::audit_raw16_frame(&bytes, 128, 96, 128 * 2).unwrap();
        assert!(audit.min >= 64);
        assert!(audit.max <= 4095);
        assert_eq!(audit.inferred_bit_depth, 12);
    }
}
