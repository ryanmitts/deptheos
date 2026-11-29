package com.deptheos.app.camera

/**
 * The OpenGL ES sources for `FocusPeaking`: the picture's draw (ES 3.0) and
 * each compute step of the measure (ES 3.1), ported from the iOS camera's Metal
 * kernels (ADR-162). The steps are in `FocusPeaking`'s comment.
 */
internal object PeakingShaders {
    /** A whole-surface quad; `rotation` turns the picture upright (0, 90, 180 or 270, clockwise). */
    const val QUAD_VERTEX = """#version 300 es
        uniform int rotation;
        out vec2 uv;
        void main() {
            vec2 p = vec2(float((gl_VertexID & 1) * 2 - 1), float((gl_VertexID >> 1) * 2 - 1));
            vec2 s = p * 0.5 + 0.5;
            if (rotation == 90) uv = vec2(1.0 - s.y, s.x);
            else if (rotation == 180) uv = vec2(1.0 - s.x, 1.0 - s.y);
            else if (rotation == 270) uv = vec2(s.y, 1.0 - s.x);
            else uv = s;
            gl_Position = vec4(p, 0.0, 1.0);
        }
    """

    /** The camera's frame into the measure's grid, unturned; four taps where it is scaled down. */
    const val FRAME_FRAGMENT = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;
        uniform samplerExternalOES camera;
        uniform mat4 transform;
        uniform vec2 tap;
        uniform int multiTap;
        in vec2 uv;
        out vec4 color;
        vec3 at(vec2 p) { return texture(camera, (transform * vec4(p, 0.0, 1.0)).xy).rgb; }
        void main() {
            vec3 c;
            if (multiTap != 0) {
                vec2 o = tap * 0.5;
                c = 0.25 * (at(uv + vec2(-o.x, -o.y)) + at(uv + vec2(o.x, -o.y)) + at(uv + vec2(-o.x, o.y)) + at(uv + vec2(o.x, o.y)));
            } else {
                c = at(uv);
            }
            color = vec4(c, 1.0);
        }
    """

    /** The picture on screen, turned upright, the peaking's marks over it; the marks are unturned, so `marksTurn` turns them as `transform` turns the frame. */
    const val SHOW_FRAGMENT = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision highp float;
        uniform samplerExternalOES camera;
        uniform sampler2D marks;
        uniform mat4 transform;
        uniform int peaking;
        uniform int marksTurn;
        in vec2 uv;
        out vec4 color;
        vec2 turn(vec2 s, int r) {
            if (r == 90) return vec2(1.0 - s.y, s.x);
            if (r == 180) return vec2(1.0 - s.x, 1.0 - s.y);
            if (r == 270) return vec2(s.y, 1.0 - s.x);
            return s;
        }
        void main() {
            vec3 c = texture(camera, (transform * vec4(uv, 0.0, 1.0)).xy).rgb;
            if (peaking != 0) {
                vec4 m = texture(marks, turn(uv, marksTurn));
                c = mix(c, m.rgb, m.a);
            }
            color = vec4(c, 1.0);
        }
    """

    private const val HEAD = """#version 310 es
        precision highp float;
        precision highp image2D;
        layout(local_size_x = 16, local_size_y = 16) in;
        ivec2 size() { return imageSize(dst); }
        bool nearBorder(ivec2 p, ivec2 s, int margin) {
            return p.x < margin || p.y < margin || p.x + margin >= s.x || p.y + margin >= s.y;
        }
    """

    private fun compute(output: String, body: String) =
        HEAD.replace("ivec2 size()", "layout($output, binding = 0) writeonly uniform highp image2D dst;\n        ivec2 size()") + body

    /** 1. One channel, gamma-encoded Rec. 709 luma (`deptheos_aligner::REC709_LUMA`), with its square for the guided filter. */
    val LUMA = compute(
        "rgba32f",
        """
        uniform highp sampler2D src;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            if (any(greaterThanEqual(p, size()))) return;
            float l = dot(texelFetch(src, p, 0).rgb, vec3(0.2126, 0.7152, 0.0722));
            imageStore(dst, p, vec4(l, l * l, 0.0, 0.0));
        }
        """,
    )

    /** Box means over a `2 radius + 1` square, the edge clamped, into `format`. */
    fun box(format: String) = compute(
        format,
        """
        uniform highp sampler2D src;
        uniform int radius;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            ivec2 s = size();
            if (any(greaterThanEqual(p, s))) return;
            vec4 sum = vec4(0.0);
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    sum += texelFetch(src, clamp(p + ivec2(dx, dy), ivec2(0), s - 1), 0);
                }
            }
            float n = float((2 * radius + 1) * (2 * radius + 1));
            imageStore(dst, p, sum / n);
        }
        """,
    )

    /** 2. The guided filter, the image its own guide: a = var / (var + eps), b = mean (1 - a). */
    val COEFFICIENTS = compute(
        "rgba16f",
        """
        uniform highp sampler2D means;
        uniform float epsilon;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            if (any(greaterThanEqual(p, size()))) return;
            vec2 m = texelFetch(means, p, 0).rg;
            float v = max(m.y - m.x * m.x, 0.0);
            float a = v / (v + epsilon);
            imageStore(dst, p, vec4(a, m.x * (1.0 - a), 0.0, 0.0));
        }
        """,
    )

    /** 3. The averaged coefficients applied: q = mean(a) I + mean(b). */
    val APPLY = compute(
        "r32f",
        """
        uniform highp sampler2D luma;
        uniform highp sampler2D coefficients;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            if (any(greaterThanEqual(p, size()))) return;
            vec2 ab = texelFetch(coefficients, p, 0).rg;
            imageStore(dst, p, vec4(ab.x * texelFetch(luma, p, 0).r + ab.y));
        }
        """,
    )

    /**
     * 4. Fine and coarse gradient energies: over four directions, the
     * strongest one-pixel step, and with it the average slope over
     * `coarseStep` pixels, scaled by `gain` and squared. Near the border the
     * coarse reads would be clamped and fake sharpness, so those write zero.
     */
    val GRADIENTS = compute(
        "rgba16f",
        """
        uniform highp sampler2D img;
        uniform int coarseStep;
        uniform float gain;
        float at(ivec2 p, ivec2 s) { return texelFetch(img, clamp(p, ivec2(0), s - 1), 0).r; }
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            ivec2 s = size();
            if (any(greaterThanEqual(p, s))) return;
            if (nearBorder(p, s, coarseStep + 1)) { imageStore(dst, p, vec4(0.0)); return; }
            float center = at(p, s);
            ivec2 dirs[4] = ivec2[4](ivec2(1, 0), ivec2(0, 1), ivec2(1, 1), ivec2(1, -1));
            float lens[4] = float[4](1.0, 1.0, 1.41421356, 1.41421356);
            float bestFine = 0.0;
            float bestCoarse = 0.0;
            for (int i = 0; i < 4; i++) {
                ivec2 d = dirs[i];
                float f = max(abs(at(p + d, s) - center), abs(center - at(p - d, s))) / lens[i];
                ivec2 dk = d * coarseStep;
                float g = max(abs(at(p + dk, s) - center), abs(center - at(p - dk, s))) / (lens[i] * float(coarseStep));
                if (f > bestFine) { bestFine = f; bestCoarse = g; }
            }
            vec2 e = vec2(bestFine, bestCoarse) * gain;
            imageStore(dst, p, vec4(e * e, 0.0, 0.0));
        }
        """,
    )

    /** A one-direction Gaussian pass (`direction` (1, 0) then (0, 1)), weights from the center out, the edge clamped. */
    val BLUR = compute(
        "rgba16f",
        """
        uniform highp sampler2D src;
        uniform ivec2 direction;
        uniform int radius;
        uniform float weights[17];
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            ivec2 s = size();
            if (any(greaterThanEqual(p, s))) return;
            vec4 sum = texelFetch(src, p, 0) * weights[0];
            for (int i = 1; i <= radius; i++) {
                sum += (texelFetch(src, clamp(p + direction * i, ivec2(0), s - 1), 0)
                      + texelFetch(src, clamp(p - direction * i, ivec2(0), s - 1), 0)) * weights[i];
            }
            imageStore(dst, p, sum);
        }
        """,
    )

    /**
     * 5. Sharpness: how far the window's fine energy exceeds its coarse,
     * over the coarse plus a noise floor from the frame's mean fine energy;
     * kept only on pixels that are on an edge themselves.
     */
    val SCORE = compute(
        "r32f",
        """
        layout(std430, binding = 1) readonly buffer Stats { vec2 stats[2]; };
        uniform highp sampler2D grad;
        uniform highp sampler2D gradAvg;
        uniform float floorScale;
        uniform float floorMin;
        uniform float coarseWeight;
        uniform float contrastMin;
        uniform float gateFraction;
        uniform int margin;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            ivec2 s = size();
            if (any(greaterThanEqual(p, s))) return;
            if (nearBorder(p, s, margin)) { imageStore(dst, p, vec4(0.0)); return; }
            float noise = max(floorMin, floorScale * stats[0].x);
            vec2 avg = texelFetch(gradAvg, p, 0).rg;
            float own = texelFetch(grad, p, 0).r;
            float v = max(avg.x - coarseWeight * avg.y, 0.0) / (avg.y + noise);
            v *= smoothstep(contrastMin, 2.0 * contrastMin, own / noise);
            v *= smoothstep(0.5 * gateFraction, gateFraction, own / max(avg.x, 1e-6));
            imageStore(dst, p, vec4(v));
        }
        """,
    )

    /** Marks grown by `radius` pixels: the largest score around. */
    val GROW = compute(
        "r32f",
        """
        uniform highp sampler2D src;
        uniform int radius;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            ivec2 s = size();
            if (any(greaterThanEqual(p, s))) return;
            float m = 0.0;
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    m = max(m, texelFetch(src, clamp(p + ivec2(dx, dy), ivec2(0), s - 1), 0).r);
                }
            }
            imageStore(dst, p, vec4(m));
        }
        """,
    )

    /** 6. Three tiers, each past the larger of a fixed level and the frame's mean plus some spreads. */
    val OVERLAY = compute(
        "rgba8",
        """
        layout(std430, binding = 1) readonly buffer Stats { vec2 stats[2]; };
        uniform highp sampler2D score;
        uniform vec3 absolute;
        uniform vec3 spread;
        uniform vec4 color0;
        uniform vec4 color1;
        uniform vec4 color2;
        uniform int margin;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            ivec2 s = size();
            if (any(greaterThanEqual(p, s))) return;
            if (nearBorder(p, s, margin)) { imageStore(dst, p, vec4(0.0)); return; }
            float mean = stats[1].x;
            float sd = sqrt(max(stats[1].y, 0.0));
            vec3 t = max(absolute, mean + spread * sd);
            float v = texelFetch(score, p, 0).r;
            vec4 o = vec4(0.0);
            if (v > t.z) o = color2;
            else if (v > t.y) o = color1;
            else if (v > t.x) o = color0;
            imageStore(dst, p, o);
        }
        """,
    )

    /** A channel's sum and sum of squares over the interior (`margin` from the edge), one per workgroup. */
    const val REDUCE = """#version 310 es
        precision highp float;
        layout(local_size_x = 16, local_size_y = 16) in;
        layout(std430, binding = 0) writeonly buffer Partials { vec2 partials[]; };
        uniform highp sampler2D src;
        uniform int margin;
        shared vec2 sums[256];
        void main() {
            ivec2 s = textureSize(src, 0);
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            uint i = gl_LocalInvocationIndex;
            vec2 v = vec2(0.0);
            if (p.x >= margin && p.y >= margin && p.x < s.x - margin && p.y < s.y - margin) {
                float x = texelFetch(src, p, 0).r;
                v = vec2(x, x * x);
            }
            sums[i] = v;
            barrier();
            for (uint stride = 128u; stride > 0u; stride >>= 1) {
                if (i < stride) sums[i] += sums[i + stride];
                barrier();
            }
            if (i == 0u) partials[gl_WorkGroupID.y * gl_NumWorkGroups.x + gl_WorkGroupID.x] = sums[0];
        }
    """

    /** The workgroups' sums into the mean and variance at `slot`. */
    const val REDUCE_FINAL = """#version 310 es
        precision highp float;
        layout(local_size_x = 256) in;
        layout(std430, binding = 0) readonly buffer Partials { vec2 partials[]; };
        layout(std430, binding = 1) buffer Stats { vec2 stats[2]; };
        uniform int count;
        uniform float pixels;
        uniform int slot;
        shared vec2 sums[256];
        void main() {
            uint i = gl_LocalInvocationIndex;
            vec2 v = vec2(0.0);
            for (int k = int(i); k < count; k += 256) v += partials[k];
            sums[i] = v;
            barrier();
            for (uint stride = 128u; stride > 0u; stride >>= 1) {
                if (i < stride) sums[i] += sums[i + stride];
                barrier();
            }
            if (i == 0u) {
                float mean = sums[0].x / pixels;
                stats[slot] = vec2(mean, max(sums[0].y / pixels - mean * mean, 0.0));
            }
        }
    """
}
