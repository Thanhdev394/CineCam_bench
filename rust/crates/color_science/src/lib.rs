//! ARRI LogC4 and D50 camera-forward-matrix transforms. Matrices are row-major.
pub const LOGC4_A: f64 = (262144.0 - 16.0) / 117.45;
pub const LOGC4_B: f64 = (1023.0 - 95.0) / 1023.0;
pub const LOGC4_C: f64 = 95.0 / 1023.0;
// Rust's powf is not const; these literals are the formula evaluated in f64.
pub const LOGC4_S: f64 = 0.1135972086105891;
pub const LOGC4_T: f64 = -0.01805699611991131;
pub const M_D50_TO_D65: [[f64; 3]; 3] = [
    [0.9555766, -0.0230393, 0.0631636],
    [-0.0282895, 1.0099416, 0.0210077],
    [0.0122982, -0.0204830, 1.3299098],
];
pub const M_XYZ_D65_TO_AWG4: [[f64; 3]; 3] = [
    [1.509216, -0.250597, -0.168811],
    [-0.491545, 1.361245, 0.097283],
    [0.0, 0.0, 0.918225],
];
pub fn linear_to_logc4(x: f64) -> f64 {
    if x < LOGC4_T { (x - LOGC4_T) / LOGC4_S }
    else { ((LOGC4_A * x + 64.0).log2() - 6.0) / 14.0 * LOGC4_B + LOGC4_C }
}
pub fn logc4_to_linear(y: f64) -> f64 {
    if y < 0.0 { y * LOGC4_S + LOGC4_T }
    else { (2.0_f64.powf(14.0 * (y - LOGC4_C) / LOGC4_B + 6.0) - 64.0) / LOGC4_A }
}
pub fn linear_to_logc4_f32(x: f32) -> f32 { linear_to_logc4(x as f64) as f32 }
pub fn logc4_to_linear_f32(y: f32) -> f32 { logc4_to_linear(y as f64) as f32 }
pub fn mul_mat3_vec3(m: [[f64; 3]; 3], v: [f64; 3]) -> [f64; 3] {
    m.map(|r| r[0] * v[0] + r[1] * v[1] + r[2] * v[2])
}
pub fn d50_to_awg4_matrix() -> [[f64; 3]; 3] {
    let mut m = [[0.0; 3]; 3];
    for i in 0..3 { for j in 0..3 { for k in 0..3 { m[i][j] += M_XYZ_D65_TO_AWG4[i][k] * M_D50_TO_D65[k][j]; } } }
    m
}
/// forward_matrix_d50 maps white-balanced camera RGB to XYZ D50; no clipping.
pub fn camera_rgb_to_logc4(rgb: [f64; 3], forward_matrix_d50: [[f64; 3]; 3], wb_gains: [f64; 3], exposure_stops: f64) -> [f64; 3] {
    let balanced = std::array::from_fn(|i| rgb[i] * wb_gains[i]);
    let xyz = mul_mat3_vec3(forward_matrix_d50, balanced);
    mul_mat3_vec3(d50_to_awg4_matrix(), xyz).map(|v| linear_to_logc4(v * 2.0_f64.powf(exposure_stops)))
}
pub fn camera_rgb_to_logc4_f32(rgb: [f32; 3], matrix: [[f32; 3]; 3], wb: [f32; 3], stops: f32) -> [f32; 3] {
    camera_rgb_to_logc4(rgb.map(f64::from), matrix.map(|r| r.map(f64::from)), wb.map(f64::from), stops as f64).map(|v| v as f32)
}
/// Map normalized linear inputs directly to bounded LogC4 outputs. Android requires >=2 points.
pub fn generate_logc4_tonemap_curve(num_points: usize) -> Vec<(f32, f32)> {
    if num_points < 2 { return Vec::new(); }
    (0..num_points).map(|i| { let x = i as f64 / (num_points - 1) as f64; (x as f32, linear_to_logc4(x).clamp(0.0, 1.0) as f32) }).collect()
}
#[cfg(test)] mod tests {
    use super::*;
    #[test] fn log_values_and_inverse() {
        assert!((linear_to_logc4(0.0)-0.092864).abs()<1e-5);
        assert!((linear_to_logc4(0.18)-0.278395).abs()<1e-5);
        for x in [-0.1,-0.01,0.0,0.18,1.0,16.0,100.0] { assert!((logc4_to_linear(linear_to_logc4(x))-x).abs()<1e-10); }
        let s = (7.0 * std::f64::consts::LN_2 * 2.0_f64.powf(7.0 - 14.0 * LOGC4_C / LOGC4_B)) / (LOGC4_A * LOGC4_B);
        let t = (2.0_f64.powf(14.0 * (-LOGC4_C / LOGC4_B) + 6.0) - 64.0) / LOGC4_A;
        assert!((s-LOGC4_S).abs()<1e-15 && (t-LOGC4_T).abs()<1e-15);
    }
    #[test] fn whites() {
        for (v, expected) in mul_mat3_vec3(M_D50_TO_D65,[0.96422,1.0,0.82521]).into_iter().zip([0.95047,1.0,1.08883]) { assert!((v-expected).abs()<1e-4); }
        for v in mul_mat3_vec3(M_XYZ_D65_TO_AWG4,[0.950456,1.0,1.089058]) { assert!((v-1.0).abs()<1e-4); }
    }
    #[test] fn curve() { let c=generate_logc4_tonemap_curve(64); assert_eq!(c.len(),64); assert!(c.iter().all(|&(x,y)| (0.0..=1.0).contains(&x)&&(0.0..=1.0).contains(&y))); assert!(c.windows(2).all(|w| w[0].0<w[1].0 && w[0].1<=w[1].1)); assert!(generate_logc4_tonemap_curve(1).is_empty()); }
}
