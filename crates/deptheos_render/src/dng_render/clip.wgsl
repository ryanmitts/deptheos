// Clipping: the channels of a drawn picture that show as 8-bit 0 or 255
// (`ends`). `clip` counts a window's pixels per channel: what the
// histogram flags, from every pixel, so a highlight a pixel wide counts
// (ADR-138). `mark` says which pixels they are (ADR-177).

@group(0) @binding(0) var picture: texture_2d<f32>;
@group(0) @binding(1) var<storage, read_write> counts: array<atomic<u32>, 6>;
@group(0) @binding(2) var<uniform> window: vec4u;
// `mark`'s: four bits a pixel, eight pixels a word, lowest first.
@group(0) @binding(1) var<storage, read_write> marks: array<u32>;
// Its `ClipTest` (x), and where the window's words go in `marks`: the
// first's place (y) and a row's words there (z).
@group(0) @binding(3) var<uniform> kind: vec4u;

// u16 codes that round to 8-bit 0 and 255 (`io::u16_to_u8`).
const BLACK: u32 = 128u;
const WHITE: u32 = 65407u;

struct Ends {
    shadows: vec3<bool>,
    highlights: vec3<bool>,
}

// The clipped channels of the picture's pixel at `at`: none past a
// straightened picture's edges, where it has no alpha.
fn ends(at: vec2u) -> Ends {
    let v = textureLoad(picture, vec2i(at), 0);
    let code = vec3u(clamp(v.rgb, vec3f(0.0), vec3f(1.0)) * 65535.0 + 0.5);
    let drawn = vec3<bool>(v.a > 0.0);
    return Ends(drawn & (code <= vec3u(BLACK)), drawn & (code >= vec3u(WHITE)));
}

var<workgroup> local: array<atomic<u32>, 6>;

@compute @workgroup_size(16, 16)
fn clip(@builtin(global_invocation_id) id: vec3u, @builtin(local_invocation_index) i: u32) {
    if (i < 6u) {
        atomicStore(&local[i], 0u);
    }
    workgroupBarrier();
    if (id.x < window.z && id.y < window.w) {
        let e = ends(window.xy + id.xy);
        for (var c = 0u; c < 3u; c++) {
            if (e.shadows[c]) {
                atomicAdd(&local[c], 1u);
            }
            if (e.highlights[c]) {
                atomicAdd(&local[3u + c], 1u);
            }
        }
    }
    workgroupBarrier();
    if (i < 6u) {
        let n = atomicLoad(&local[i]);
        if (n > 0u) {
            atomicAdd(&counts[i], n);
        }
    }
}

@compute @workgroup_size(16, 16)
fn mark(@builtin(global_invocation_id) id: vec3u) {
    let stride = (window.z + 7u) / 8u;
    if (id.x >= stride || id.y >= window.w) {
        return;
    }
    let first = id.x * 8u;
    var word = 0u;
    for (var i = 0u; i < min(8u, window.z - first); i++) {
        let e = ends(window.xy + vec2u(first + i, id.y));
        var bits: u32;
        switch kind.x {
            case 0u: {
                bits = select(0u, 1u, any(e.highlights)) | select(0u, 2u, any(e.shadows));
            }
            case 1u: {
                bits = dot(vec3u(e.shadows), vec3u(1u, 2u, 4u));
            }
            default: {
                bits = dot(vec3u(e.highlights), vec3u(1u, 2u, 4u));
            }
        }
        word |= bits << (4u * i);
    }
    marks[kind.y + id.y * kind.z + id.x] = word;
}
