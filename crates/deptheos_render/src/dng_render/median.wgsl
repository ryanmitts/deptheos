// The base's median passes, after `values_common.wgsl` and
// `median_along`, which `values.rs` writes for the median's radius: the
// median along a row (`across`) or a column of the source's
// `2 * radius + 1` values around `p`.

// The median along each row.
@compute @workgroup_size(16, 16)
fn median_rows(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= job.dst.z || gid.y >= job.dst.w) {
        return;
    }
    let p = vec2i(job.dst.xy + gid.xy);
    textureStore(dst, vec2i(job.at.xy + gid.xy), vec4f(median_along(p, true), 0.0, 0.0, 0.0));
}

// The log brightness (`light`, its origin `more.xy`) without detail finer
// than the median: each value clamped between the median down the rows'
// medians and, with `n.z` set, the coarse median, whose cells are `n.x`
// pixels.
@compute @workgroup_size(16, 16)
fn detail_free(@builtin(global_invocation_id) gid: vec3u) {
    if (gid.x >= job.dst.z || gid.y >= job.dst.w) {
        return;
    }
    let p = vec2i(job.dst.xy + gid.xy);
    let fine = median_along(p, false);
    var out = fine;
    if (job.n.z != 0u) {
        let wide = enlarged(coarse, vec2u(p), job.n.x, vec2u(0u), textureDimensions(coarse)).r;
        let l = load(light, p, job.more.xy);
        out = clamp(l, min(fine, wide), max(fine, wide));
    }
    textureStore(dst, vec2i(job.at.xy + gid.xy), vec4f(out, 0.0, 0.0, 0.0));
}

