//! Print the adapter, negotiated capabilities, and optional format support.
//! Run with: cargo run -p deptheos_gpu --features examples --example gpu_info

fn main() {
    let ctx = match deptheos_gpu::GpuContext::new() {
        Ok(ctx) => ctx,
        Err(e) => {
            eprintln!("GPU init failed: {e}");
            std::process::exit(1);
        }
    };

    println!(
        "adapter:  {} ({:?}, {:?})",
        ctx.adapter_info.name, ctx.adapter_info.device_type, ctx.adapter_info.backend
    );
    println!("timestamp queries: {}", ctx.timestamp_queries);
    println!("format support: {:#?}", ctx.format_support);
    println!("source format:     {:?}", ctx.source_format());
    println!("map format:        {:?}", ctx.map_format());

    let limits = ctx.device.limits();
    println!("max texture dim:   {}", limits.max_texture_dimension_2d);
    println!("max buffer size:   {} MiB", limits.max_buffer_size / (1024 * 1024));
    // What caps a frame's size: one accumulator level is one binding.
    println!("max storage binding: {} MiB", limits.max_storage_buffer_binding_size >> 20);
    println!("max workgroup invocations: {}", limits.max_compute_invocations_per_workgroup);
    println!("max storage buffers/stage: {}", limits.max_storage_buffers_per_shader_stage);
    println!("max storage textures/stage: {}", limits.max_storage_textures_per_shader_stage);
}
