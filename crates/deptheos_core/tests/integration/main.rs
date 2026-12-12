//! The integration tests, as one binary: separate ones would each link
//! wgpu and the native libraries, and run one after another.

mod common;

mod alignment;
mod contribution;
mod corrupt;
mod decode;
mod demosaic;
mod depth;
mod golden;
mod hard;
mod known;
mod pyramid;
mod ring;
mod staging;
mod upload;
mod warp;
mod wavelet;
