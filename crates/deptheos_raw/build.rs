//! Builds LibRaw (the submodule `native/vendor/LibRaw` at the repo root) and
//! this crate's C API (`native/raw_c_api.cpp`) into static libraries. LibRaw
//! is reused from the per-user native cache when one of the same build
//! exists (`native_build::native_cache`); the C API always compiles.

use std::path::{Path, PathBuf};

use native_build::build_sources::collect_sources;
use native_build::flags::{self, Flags};
use native_build::native_cache;

/// LibRaw's placeholder stubs for builds without postprocessing. They define
/// the same symbols as the real implementations, so linking both clashes.
const LIBRAW_EXCLUDED: &[&str] = &[
    "postprocessing/postprocessing_ph.cpp",
    "preprocessing/preprocessing_ph.cpp",
    "write/write_ph.cpp",
];

fn main() {
    let manifest = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
    let native = manifest.join("../../native");
    let libraw = native.join("vendor/LibRaw");

    println!("cargo:rerun-if-changed=native");
    println!("cargo:rerun-if-changed=build.rs");
    // `raw_c_api.h` for dependents' native code (deptheos_dng reads it as
    // DEP_DEPTHEOS_RAW_INCLUDE): DtRawMetadata is handed through unchanged.
    println!("cargo:include={}", manifest.join("native").display());

    if !libraw.join("src").is_dir() {
        panic!(
            "LibRaw sources not found at {}. It is a git submodule — run:\n    \
             git submodule update --init native/vendor/LibRaw",
            libraw.display()
        );
    }
    // A directory is watched recursively, so this covers LibRaw's headers
    // (libraw/, internal/) as well as its sources.
    println!("cargo:rerun-if-changed={}", libraw.display());

    // Emission order is link order, most-dependent first: the C API, then
    // LibRaw.
    libraw_build(&manifest, &libraw, Code::Ours)
        .file(manifest.join("native/raw_c_api.cpp"))
        .compile("deptheos_raw_native");

    let inputs = [libraw.clone(), manifest.join("build.rs"), manifest.join("../native_build/src")];
    native_cache::build_or_reuse("libraw", &["deptheos_libraw"], &inputs, || {
        let sources = collect_sources(&libraw.join("src"), "cpp", true, LIBRAW_EXCLUDED);
        libraw_build(&manifest, &libraw, Code::LibRaw).files(&sources).compile("deptheos_libraw");
    });
    // After LibRaw, which uses it, and on a cached build too.
    OpenMp::of(cc::Build::new().cpp(true)).link();
    flags::link_android_libcxx();
}

/// Where LibRaw's OpenMP comes from. LibRaw parallelizes decoding and
/// demosaicing with it (GCD on Apple, no flag); without it a 45 MP CR3
/// takes about 1.1 s on one core.
#[derive(Clone, Copy, PartialEq, Eq)]
enum OpenMp {
    /// MSVC's, `vcomp140.dll`, which the Windows installer ships with the
    /// VC++ runtime.
    Msvc,
    /// GCC's libgomp on Linux, which ships with GCC. Clang there would need
    /// LLVM's libomp, so a clang build stays on one core.
    Gomp,
    /// The NDK's static `libomp.a`, linked into the one native library.
    NdkStatic,
    /// None: Apple, and Linux with clang.
    Off,
}

impl OpenMp {
    fn of(build: &cc::Build) -> Self {
        let os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
        let compiler = build.get_compiler();
        if std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc") {
            Self::Msvc
        } else if os == "linux" && compiler.is_like_gnu() {
            Self::Gomp
        } else if os == "android" {
            Self::NdkStatic
        } else {
            Self::Off
        }
    }

    fn compile_flag(self) -> Option<&'static str> {
        match self {
            Self::Msvc => Some("/openmp"),
            Self::Gomp | Self::NdkStatic => Some("-fopenmp"),
            Self::Off => None,
        }
    }

    /// Prints the runtime's link lines.
    fn link(self) {
        match self {
            Self::Gomp => println!("cargo:rustc-link-lib=gomp"),
            Self::NdkStatic => {
                let lib = ndk_libomp(&cc::Build::new().cpp(true).get_compiler());
                println!("cargo:rustc-link-search=native={}", lib.parent().unwrap().display());
                println!("cargo:rustc-link-lib=static=omp");
            }
            Self::Msvc | Self::Off => {}
        }
    }
}

/// The NDK's `libomp.a` for the target, which its clang knows the path of.
fn ndk_libomp(compiler: &cc::Tool) -> PathBuf {
    let out = compiler
        .to_command()
        .arg("-print-file-name=libomp.a")
        .output()
        .expect("the NDK's clang runs");
    let path = PathBuf::from(String::from_utf8_lossy(&out.stdout).trim());
    assert!(path.is_absolute() && path.is_file(), "the NDK has no libomp.a: {}", path.display());
    path
}

/// Whose code a build compiles, which decides its warnings
/// (`native_build::flags`).
#[derive(Clone, Copy, PartialEq, Eq)]
enum Code {
    /// LibRaw's.
    LibRaw,
    /// The C API in `native/`, which includes LibRaw's headers.
    Ours,
}

/// Settings LibRaw and the C API over it share.
fn libraw_build(manifest: &Path, libraw: &Path, code: Code) -> cc::Build {
    let mut build = cc::Build::new();
    build.cpp(true).std("c++17").include(manifest.join("native"));
    match code {
        Code::Ours => build.ours(&[libraw.to_path_buf()]),
        Code::LibRaw => build.include(libraw).vendored(),
    };

    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows") {
        // Static link: suppress LibRaw's dllimport/dllexport decoration.
        build.define("LIBRAW_NODLL", None);
        build.define("NOMINMAX", None);
    }
    if let Some(flag) = OpenMp::of(&build).compile_flag() {
        build.flag(flag);
    }
    build
}
