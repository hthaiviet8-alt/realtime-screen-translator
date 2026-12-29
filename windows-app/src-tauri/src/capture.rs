/// Frame differencing and cursor/region capture helpers.
/// Uses downsampled L1 pixel diff so static frames skip OCR completely (<1% idle CPU).

#[derive(Debug, Clone, Copy)]
pub struct CaptureRect {
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
}

#[derive(Debug, Clone, Copy)]
pub enum CaptureMode {
    HoverCursor { box_w: u32, box_h: u32 },
    Region(CaptureRect),
    FullScreen,
}

/// Computes normalized mean absolute difference (0.0..=1.0) between two equal-sized grayscale buffers.
pub fn frame_diff_ratio(prev: &[u8], curr: &[u8]) -> f32 {
    if prev.is_empty() || prev.len() != curr.len() {
        return 1.0;
    }
    let sum: u64 = prev
        .iter()
        .zip(curr.iter())
        .map(|(a, b)| a.abs_diff(*b) as u64)
        .sum();
    (sum as f64 / (prev.len() as f64 * 255.0)) as f32
}

/// Estimates average luminance (0..=255) of a region to choose light/dark text & contrasting stroke.
pub fn average_luminance(gray: &[u8]) -> u8 {
    if gray.is_empty() {
        return 255;
    }
    let sum: u64 = gray.iter().map(|&v| v as u64).sum();
    (sum / gray.len() as u64) as u8
}

/// Returns true if the frame changed enough to trigger OCR.
pub fn should_trigger_ocr(prev: &[u8], curr: &[u8], threshold: f32) -> bool {
    frame_diff_ratio(prev, curr) >= threshold
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn static_frames_do_not_trigger() {
        let a = vec![100u8; 64];
        let b = vec![100u8; 64];
        assert!(!should_trigger_ocr(&a, &b, 0.03));
    }

    #[test]
    fn changed_frames_trigger() {
        let a = vec![0u8; 64];
        let b = vec![200u8; 64];
        assert!(should_trigger_ocr(&a, &b, 0.03));
    }
}
