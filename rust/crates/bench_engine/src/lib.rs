//! Platform-independent benchmark measurements. Timestamps must be monotonic sensor timestamps.
use std::fmt::Write;
#[derive(Debug, Default)]
pub struct FrameTimingCollector { timestamps: Vec<i64> }
#[derive(Debug, Default, Clone, PartialEq)]
pub struct TimingStats {
    pub frame_count: usize, pub duration_sec: f64, pub avg_fps: f64,
    pub first_3s_fps: f64, pub last_3s_fps: f64,
    pub delta_min_ms: f64, pub delta_p50_ms: f64, pub delta_p95_ms: f64,
    pub delta_p99_ms: f64, pub delta_max_ms: f64, pub dropped_frames: usize, pub throttled: bool,
    pub invalid_deltas: usize,
}
impl FrameTimingCollector {
    pub fn new() -> Self { Self::default() }
    pub fn push_timestamp_ns(&mut self, ts_ns: i64) { self.timestamps.push(ts_ns); }
    pub fn summarize(&self) -> TimingStats {
        let mut s = TimingStats { frame_count: self.timestamps.len(), ..Default::default() };
        // Invalid ordering makes the entire time-series unsuitable for rate calculations.
        s.invalid_deltas = self.timestamps.windows(2).filter(|w| w[1] <= w[0]).count();
        if self.timestamps.len() < 2 || s.invalid_deltas != 0 { return s; }
        let t = &self.timestamps;
        s.duration_sec = (t[t.len()-1] as i128 - t[0] as i128) as f64 / 1e9;
        s.avg_fps = (t.len()-1) as f64 / s.duration_sec;
        // Count intervals wholly within the first/last three seconds; divide by their actual span.
        let first_end = t.partition_point(|x| (*x as i128 - t[0] as i128) <= 3_000_000_000);
        let last_start = t.partition_point(|x| (t[t.len()-1] as i128 - *x as i128) > 3_000_000_000);
        fn fps(t: &[i64]) -> f64 { if t.len()<2 { 0.0 } else { (t.len()-1) as f64 * 1e9 / (t[t.len()-1] as i128-t[0] as i128) as f64 } }
        s.first_3s_fps = fps(&t[..first_end]); s.last_3s_fps = fps(&t[last_start..]);
        let mut d: Vec<f64> = t.windows(2).map(|w| (w[1] as i128-w[0] as i128) as f64 / 1e6).collect();
        s.dropped_frames = d.iter().filter(|&&v| v > 45.0).count();
        d.sort_by(f64::total_cmp);
        let p = |q: f64| d[((q * d.len() as f64).ceil() as usize).saturating_sub(1)];
        s.delta_min_ms=d[0]; s.delta_p50_ms=p(0.50); s.delta_p95_ms=p(0.95); s.delta_p99_ms=p(0.99); s.delta_max_ms=d[d.len()-1];
        s.throttled = s.first_3s_fps > 0.0 && s.last_3s_fps < s.first_3s_fps * 0.90;
        s
    }
}
#[derive(Debug, Clone, PartialEq)]
pub struct RawAuditResult { pub min: u16, pub max: u16, pub p50: u16, pub p99: u16, pub non_zero_ratio: f64, pub inferred_bit_depth: u8 }
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RawAuditError { Empty, StrideTooSmall, BufferTooSmall, SizeOverflow }
/// The slice starts at pixel (0,0). Padding after the last row is not required.
pub fn audit_raw16_frame(raw_bytes: &[u8], width: usize, height: usize, row_stride_bytes: usize) -> Result<RawAuditResult, RawAuditError> {
    if width == 0 || height == 0 { return Err(RawAuditError::Empty); }
    let row = width.checked_mul(2).ok_or(RawAuditError::SizeOverflow)?;
    if row_stride_bytes < row { return Err(RawAuditError::StrideTooSmall); }
    let need = (height-1).checked_mul(row_stride_bytes).and_then(|n| n.checked_add(row)).ok_or(RawAuditError::SizeOverflow)?;
    let count = width.checked_mul(height).ok_or(RawAuditError::SizeOverflow)?;
    if raw_bytes.len() < need { return Err(RawAuditError::BufferTooSmall); }
    let mut histogram = vec![0usize; 65536];
    for y in 0..height { for p in raw_bytes[y*row_stride_bytes..y*row_stride_bytes+row].chunks_exact(2) { histogram[u16::from_le_bytes([p[0],p[1]]) as usize] += 1; } }
    let min = histogram.iter().position(|&n| n>0).unwrap() as u16;
    let max = histogram.iter().rposition(|&n| n>0).unwrap() as u16;
    let percentile = |numerator: usize| { let target = (count / 100)*numerator + ((count % 100)*numerator + 99)/100; let mut sum=0; for (i,n) in histogram.iter().enumerate() { sum+=n; if sum>=target { return i as u16; } } unreachable!() };
    Ok(RawAuditResult { min, max, p50: percentile(50), p99: percentile(99), non_zero_ratio: (count-histogram[0]) as f64 / count as f64, inferred_bit_depth: if max<=1023 {10} else if max<=4095 {12} else if max<=16383 {14} else {16} })
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Badge { Pass, Warn, Fail }
impl std::fmt::Display for Badge { fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str(match self { Self::Pass=>"PASS", Self::Warn=>"WARN", Self::Fail=>"FAIL" }) } }
#[derive(Debug, Default, Clone)]
pub struct DeviceInfo { pub manufacturer: String, pub model: String, pub android_version: String, pub camera_id: String }
/// Status must be assigned from actual evidence by the caller; None means untested.
#[derive(Debug, Default, Clone)]
pub struct Suite1Result { pub details: String }
#[derive(Debug, Default, Clone)]
pub struct Suite2Result { pub raw_24fps: Option<Badge>, pub sensor_bit_depth: Option<Badge>, pub timing: Option<TimingStats>, pub raw_audit: Option<RawAuditResult>, pub details: String }
#[derive(Debug, Default, Clone)]
pub struct Suite3Result { pub hlg10: Option<Badge>, pub custom_curve: Option<Badge>, pub details: String }
#[derive(Debug, Default, Clone)]
pub struct Suite4Result { pub gpu_under_budget: Option<Badge>, pub hevc_10bit: Option<Badge>, pub details: String }
#[derive(Debug, Default, Clone)]
pub struct ReportBuilder { pub device: DeviceInfo, pub suite1: Suite1Result, pub suite2: Suite2Result, pub suite3: Suite3Result, pub suite4: Suite4Result }
impl ReportBuilder {
    pub fn render_markdown(&self) -> String {
        let mut out=String::from("# CinemaCam Benchmark\n\n## Executive Summary\n\n| Benchmark | Status |\n| --- | --- |\n");
        for (name,status) in [("RAW 24fps Open Gate",self.suite2.raw_24fps),("True Sensor Bit Depth",self.suite2.sensor_bit_depth),("Plan B: 10-bit HLG10",self.suite3.hlg10),("Plan B: ISP Custom LogC4 Curve",self.suite3.custom_curve),("Rust GPU Malvar+LogC4 (< 41.67ms)",self.suite4.gpu_under_budget),("3088×2160 10-bit HEVC (Surface / P010)",self.suite4.hevc_10bit)] { let _=writeln!(out,"| {} | {} |",name,status.map_or("WARN".to_string(), |b| b.to_string())); }
        let _=write!(out,"\nUntested entries are WARN, not passes. Observed RAW bit depth is a lower bound, not proof of native ADC depth.\n\n## Device\n\n- Manufacturer: {}\n- Model: {}\n- Android: {}\n- Camera ID: {}\n\n## Suite 1: Static audit\n\n{}\n\n## Suite 2: RAW Open Gate\n\n{}\n\nTiming: {:?}\n\nRAW audit: {:?}\n\n## Suite 3: Plan B\n\n{}\n\n## Suite 4: GPU and HEVC\n\n{}\n",self.device.manufacturer,self.device.model,self.device.android_version,self.device.camera_id,self.suite1.details,self.suite2.details,self.suite2.timing,self.suite2.raw_audit,self.suite3.details,self.suite4.details);
        out
    }
}
#[cfg(test)] mod tests {
 use super::*;
 #[test] fn timing() { let mut a=FrameTimingCollector::new(); for i in 0..192 { a.push_timestamp_ns(i*41_666_667); } let s=a.summarize(); assert!((s.avg_fps-24.0).abs()<0.001 && !s.throttled && s.dropped_frames==0); let mut b=FrameTimingCollector::new(); let mut t=0; for i in 0..190 { b.push_timestamp_ns(t); t+=if i<100 {41_666_667} else {66_666_667}; } let s=b.summarize(); assert!(s.throttled && s.dropped_frames>0); }
 #[test] fn raw() { for (vals,bits) in [([0u16,1,500,1023],10),([0,12,2048,4095],12)] { let mut b=Vec::new(); for row in vals.chunks(2) { for v in row { b.extend(v.to_le_bytes()); } b.extend([255,255]); } let a=audit_raw16_frame(&b,2,2,6).unwrap(); assert_eq!((a.min,a.max,a.p50,a.p99,a.inferred_bit_depth),(0,vals[3],vals[1],vals[3],bits)); assert_eq!(a.non_zero_ratio,0.75); } assert_eq!(audit_raw16_frame(&[],2,2,4),Err(RawAuditError::BufferTooSmall)); }
 #[test] fn report() { let mut r=ReportBuilder::default(); r.suite2.raw_24fps=Some(Badge::Pass); let s=r.render_markdown(); assert!(s.contains("| RAW 24fps Open Gate | PASS |")); assert!(s.contains("| Plan B: 10-bit HLG10 | WARN |")); assert!(s.contains("## Suite 4")); }
}
