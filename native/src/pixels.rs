//! Bounded, opaque ARGB conversion and exact change bounds. The canonical surface is
//! never owned by this kernel; input/output slices must be non-overlapping.
#[derive(Clone, Copy, Debug)]
pub enum Format {
    Rgb565,
    Rgb888,
}

impl Format {
    pub fn stride(self) -> usize {
        match self {
            Self::Rgb565 => 2,
            Self::Rgb888 => 4,
        }
    }
}

#[inline]
fn rgb565(value: u16) -> u32 {
    let v = u32::from(value);
    let r = (v >> 11) & 31;
    let g = (v >> 5) & 63;
    let b = v & 31;
    0xff00_0000 | (((r << 3) | (r >> 2)) << 16)
        | (((g << 2) | (g >> 4)) << 8) | ((b << 3) | (b >> 2))
}

pub fn convert_scalar(format: Format, src: &[u8], dst: &mut [u32]) {
    assert_eq!(src.len() / format.stride(), dst.len());
    match format {
        Format::Rgb565 => {
            for (s, d) in src.chunks_exact(2).zip(dst) {
                *d = rgb565(u16::from_le_bytes([s[0], s[1]]));
            }
        }
        Format::Rgb888 => {
            for (s, d) in src.chunks_exact(4).zip(dst) {
                *d = u32::from_le_bytes([s[0], s[1], s[2], 255]);
            }
        }
    }
}

pub fn convert(format: Format, src: &[u8], dst: &mut [u32]) {
    assert_eq!(src.len(), dst.len() * format.stride());
    #[cfg(target_arch = "aarch64")]
    if std::arch::is_aarch64_feature_detected!("neon") {
        // SAFETY: slices are disjoint, lengths checked and NEON supported.
        let n = unsafe { neon::convert(format, src, dst) };
        convert_scalar(format, &src[n * format.stride()..], &mut dst[n..]);
        return;
    }
    convert_scalar(format, src, dst);
}

pub fn bounds_scalar(a: &[u32], b: &[u32]) -> Option<(usize, usize)> {
    assert_eq!(a.len(), b.len());
    let left = a.iter().zip(b).position(|(x, y)| x != y)?;
    let right = a.iter().zip(b).rposition(|(x, y)| x != y).unwrap() + 1;
    Some((left, right))
}

pub fn bounds(a: &[u32], b: &[u32]) -> Option<(usize, usize)> {
    assert_eq!(a.len(), b.len());
    #[cfg(target_arch = "aarch64")]
    if std::arch::is_aarch64_feature_detected!("neon") {
        // SAFETY: lengths checked; only complete vectors are loaded.
        return unsafe { neon::bounds(a, b) };
    }
    bounds_scalar(a, b)
}

#[cfg(target_arch = "aarch64")]
mod neon {
    use super::Format;
    use std::arch::aarch64::*;

    #[target_feature(enable = "neon")]
    pub unsafe fn convert(format: Format, src: &[u8], dst: &mut [u32]) -> usize {
        // SAFETY: the caller validates lengths; vector loads/stores stay inside each
        // complete chunk. NEON vld1 supports unaligned byte addresses.
        unsafe {
            match format {
                Format::Rgb565 => {
                    let n = dst.len() / 8 * 8;
                    for i in (0..n).step_by(8) {
                        let word = vreinterpretq_u16_u8(vld1q_u8(src.as_ptr().add(i * 2)));
                        let r = vshrq_n_u16::<11>(word);
                        let g = vandq_u16(vshrq_n_u16::<5>(word), vdupq_n_u16(63));
                        let b = vandq_u16(word, vdupq_n_u16(31));
                        let r = vorrq_u16(vshlq_n_u16::<3>(r), vshrq_n_u16::<2>(r));
                        let g = vorrq_u16(vshlq_n_u16::<2>(g), vshrq_n_u16::<4>(g));
                        let b = vorrq_u16(vshlq_n_u16::<3>(b), vshrq_n_u16::<2>(b));
                        let lo = vorrq_u32(vdupq_n_u32(0xff00_0000),
                            vorrq_u32(vshlq_n_u32::<16>(vmovl_u16(vget_low_u16(r))),
                            vorrq_u32(vshlq_n_u32::<8>(vmovl_u16(vget_low_u16(g))), vmovl_u16(vget_low_u16(b)))));
                        let hi = vorrq_u32(vdupq_n_u32(0xff00_0000),
                            vorrq_u32(vshlq_n_u32::<16>(vmovl_u16(vget_high_u16(r))),
                            vorrq_u32(vshlq_n_u32::<8>(vmovl_u16(vget_high_u16(g))), vmovl_u16(vget_high_u16(b)))));
                        vst1q_u32(dst.as_mut_ptr().add(i), lo);
                        vst1q_u32(dst.as_mut_ptr().add(i + 4), hi);
                    }
                    n
                }
                Format::Rgb888 => {
                    let n = dst.len() / 4 * 4;
                    for i in (0..n).step_by(4) {
                        let v = vreinterpretq_u32_u8(vld1q_u8(src.as_ptr().add(i * 4)));
                        vst1q_u32(dst.as_mut_ptr().add(i), vorrq_u32(v, vdupq_n_u32(0xff00_0000)));
                    }
                    n
                }
            }
        }
    }

    #[target_feature(enable = "neon")]
    pub unsafe fn bounds(a: &[u32], b: &[u32]) -> Option<(usize, usize)> {
        // SAFETY: vector ranges are within both equal-length slices.
        unsafe {
            let mut left = 0;
            let mut right = a.len();
            while right - left >= 4 {
                let eq = vceqq_u32(vld1q_u32(a.as_ptr().add(left)), vld1q_u32(b.as_ptr().add(left)));
                if vminvq_u32(eq) != u32::MAX {
                    break;
                }
                left += 4;
            }
            while left < right && a[left] == b[left] {
                left += 1;
            }
            if left == right {
                return None;
            }
            while right - left >= 4 {
                let i = right - 4;
                let eq = vceqq_u32(vld1q_u32(a.as_ptr().add(i)), vld1q_u32(b.as_ptr().add(i)));
                if vminvq_u32(eq) != u32::MAX {
                    break;
                }
                right -= 4;
            }
            while a[right - 1] == b[right - 1] {
                right -= 1;
            }
            Some((left, right))
        }
    }
}

/// C ABI used by the bounded JNI bridge. No Java pointer is retained.
/// # Safety
/// src must be readable for count*stride bytes; dst must be aligned, writable
/// for count u32 elements, and disjoint from src. The bridge validates ranges.
#[no_mangle]
pub unsafe extern "C" fn evnc_convert(format: u32, src: *const u8, dst: *mut u32, count: usize) -> i32 {
    let format = match format {
        2 => Format::Rgb565,
        4 => Format::Rgb888,
        _ => return 0,
    };
    if count == 0 || count > 131_072 || src.is_null() || dst.is_null() || !dst.is_aligned() {
        return 0;
    }
    // SAFETY: C ABI caller contract, with the size and alignment bounded above.
    let (src, dst) = unsafe {
        (std::slice::from_raw_parts(src, count * format.stride()), std::slice::from_raw_parts_mut(dst, count))
    };
    convert(format, src, dst);
    1
}

/// # Safety
/// a and b must each be aligned, readable for count u32 values.
/// Encodes [left,right) as high/low 32-bit values; zero means identical.
#[no_mangle]
pub unsafe extern "C" fn evnc_bounds(a: *const u32, b: *const u32, count: usize) -> u64 {
    if count == 0 || count > 16_384 || a.is_null() || b.is_null() || !a.is_aligned() || !b.is_aligned() {
        return 0;
    }
    // SAFETY: read-only slices validated by the ABI caller.
    let (a, b) = unsafe { (std::slice::from_raw_parts(a, count), std::slice::from_raw_parts(b, count)) };
    bounds(a, b).map_or(0, |(l, r)| ((l as u64) << 32) | r as u64)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exhaustive_565_and_unaligned_888_tails() {
        let bytes: Vec<_> = (0..=u16::MAX).flat_map(u16::to_le_bytes).collect();
        let mut a = vec![0; 65_536];
        let mut b = a.clone();
        convert_scalar(Format::Rgb565, &bytes, &mut a);
        convert(Format::Rgb565, &bytes, &mut b);
        assert_eq!(a, b);
        let bytes: Vec<_> = (0..515).map(|i| (i * 71 + 17) as u8).collect();
        for count in 0..=128 {
            let mut a = vec![0; count];
            let mut b = a.clone();
            let src = &bytes[1..1 + count * 4];
            convert_scalar(Format::Rgb888, src, &mut a);
            convert(Format::Rgb888, src, &mut b);
            assert_eq!(a, b);
        }
    }

    #[test]
    fn exact_bounds_for_all_lane_and_tail_positions() {
        for n in 0..67 {
            let a = vec![7; n];
            let mut b = a.clone();
            assert_eq!(bounds(&a, &b), None);
            for i in 0..n {
                for j in i..n {
                    b[i] = 8;
                    b[j] = 9;
                    assert_eq!(bounds(&a, &b), Some((i, j + 1)));
                    b[i] = 7;
                    b[j] = 7;
                }
            }
        }
    }
}
