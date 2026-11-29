//! What an export's choices write, for the desktop's Export dialog and
//! both phones' Export sheets: the bit depth, whether it is a choice, and
//! the color space an adjusted camera RAW render picks.

use super::ExportFormat;
use crate::ExportSpace;

/// What the stack being exported offers.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ExportSource {
    /// A camera RAW or DNG stack.
    pub linear: bool,
    /// The stack has 16 bits to write.
    pub sixteen_bit: bool,
    /// The render has an adjustment set: 16 bits are written, and a RAW
    /// render picks its space.
    pub adjusted: bool,
}

/// What the sheet's choices are set to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ExportAsked {
    pub format: ExportFormat,
    pub sixteen_bit: bool,
    pub space: ExportSpace,
}

/// What the sheet shows and the file is written with.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ExportResolved {
    /// The space is a choice: an adjusted camera RAW render's JPEG, PNG
    /// or TIFF.
    pub offers_spaces: bool,
    /// The spaces the format can write, in the order offered.
    pub spaces: Vec<ExportSpace>,
    /// The space written: Adobe RGB in place of a ProPhoto it can't write.
    pub space: ExportSpace,
    /// The depth is not a choice: fixed by JPEG (8), DNG (16), 8-bit
    /// frames unadjusted (8) or ProPhoto (16).
    pub depth_fixed: bool,
    /// The file is written with 16 bits.
    pub sixteen_bit: bool,
}

/// What `asked` writes for `source`.
pub fn resolve(asked: ExportAsked, source: ExportSource) -> ExportResolved {
    let format = asked.format;
    let sixteen = source.sixteen_bit || source.adjusted;
    let offers_spaces = ExportSpace::offered(format, source.linear, source.adjusted);
    let space = asked.space.for_format(format, sixteen);
    let prophoto = offers_spaces && space == ExportSpace::ProPhoto;
    ExportResolved {
        offers_spaces,
        spaces: ExportSpace::ALL.into_iter().filter(|s| s.is_available(format, sixteen)).collect(),
        space,
        depth_fixed: format.is_depth_fixed(sixteen) || prophoto,
        sixteen_bit: format.depth(asked.sixteen_bit || prophoto, sixteen),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ExportFormat::{Dng, Jpeg, Png, Tiff};
    use ExportSpace::{AdobeRgb, DisplayP3, ProPhoto, Srgb};

    fn source(linear: bool, sixteen_bit: bool, adjusted: bool) -> ExportSource {
        ExportSource { linear, sixteen_bit, adjusted }
    }

    /// 16 bits only where the stack has them or it is adjusted: 8-bit
    /// frames unadjusted write 8, the depth fixed; otherwise the choice is
    /// kept, but for JPEG (8) and DNG (16).
    #[test]
    fn sixteen_bits_where_the_stack_has_them_or_is_adjusted() {
        // (16-bit frames, adjusted, format, 16 asked) → (depth fixed, 16 written)
        let cases = [
            (false, false, Tiff, true, (true, false)),
            (false, false, Png, true, (true, false)),
            (false, false, Jpeg, true, (true, false)),
            (true, false, Tiff, true, (false, true)),
            (true, false, Tiff, false, (false, false)),
            (true, false, Png, true, (false, true)),
            (true, false, Jpeg, true, (true, false)),
            (false, true, Tiff, true, (false, true)),
            (false, true, Png, false, (false, false)),
            (false, true, Jpeg, true, (true, false)),
            (true, false, Dng, false, (true, true)),
        ];
        for (sixteen_bit, adjusted, format, asked, want) in cases {
            let asked = ExportAsked { format, sixteen_bit: asked, space: Srgb };
            let r = resolve(asked, source(false, sixteen_bit, adjusted));
            assert_eq!((r.depth_fixed, r.sixteen_bit), want, "{sixteen_bit} {adjusted} {asked:?}");
        }
    }

    /// An adjusted RAW render offers the four spaces, ProPhoto only at 16
    /// bits, which it holds; unadjusted, as DNG or a standard stack, it
    /// offers none.
    #[test]
    fn an_adjusted_raw_render_picks_its_space() {
        let all = ExportSpace::ALL.to_vec();
        let no_prophoto = vec![Srgb, DisplayP3, AdobeRgb];
        // (linear, adjusted, format, space, 16 asked) →
        // (offers spaces, spaces, space written, 16 written, depth fixed)
        let cases = [
            (true, true, Tiff, ProPhoto, false, (true, all.clone(), ProPhoto, true, true)),
            (true, true, Jpeg, ProPhoto, false, (true, no_prophoto, AdobeRgb, false, true)),
            (true, true, Tiff, DisplayP3, false, (true, all.clone(), DisplayP3, false, false)),
            (true, true, Dng, ProPhoto, false, (false, all.clone(), ProPhoto, true, true)),
            (true, false, Tiff, DisplayP3, true, (false, all.clone(), DisplayP3, true, false)),
            (false, true, Tiff, DisplayP3, true, (false, all, DisplayP3, true, false)),
        ];
        for (linear, adjusted, format, space, sixteen_bit, want) in cases {
            let asked = ExportAsked { format, sixteen_bit, space };
            let r = resolve(asked, source(linear, true, adjusted));
            let seen = (r.offers_spaces, r.spaces, r.space, r.sixteen_bit, r.depth_fixed);
            assert_eq!(seen, want, "{linear} {adjusted} {asked:?}");
        }
    }
}
