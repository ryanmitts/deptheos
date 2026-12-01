// Passes that run over a band of rows, and images held as a ring of rows.
// The CPU side is `bands.rs`.

#define_import_path deptheos::bands

struct Band {
    // The dispatch's first output row.
    first_row: u32,
    // Takes a row of the banded image to its row in the texture: all ones
    // where every row is held.
    row_mask: u32,
    // The banded image's height, which its texture may not have.
    height: u32,
}

// Where pixel `p` of the banded image is in its texture.
fn band_texel(p: vec2u, band: Band) -> vec2u {
    return vec2u(p.x, p.y & band.row_mask);
}
