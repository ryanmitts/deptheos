//! The bridge's surface, one sorted line per exported function, method,
//! record field and enum variant, against `tests/surface.snap`, so a
//! change to what the phones see shows in review. Read from the metadata
//! UniFFI puts in the built library, as the binding generators read it.
//!
//! To accept a change, run `DEPTHEOS_UPDATE_SNAPSHOT=1 cargo test -p
//! deptheos_ffi --test surface`, read the diff, then build both phones
//! (`just phones`).

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

use uniffi_meta::{FnParamMetadata, Metadata, Type};

/// `ty` as the Rust side names it.
fn ty(t: &Type) -> String {
    match t {
        Type::UInt8 => "u8".into(),
        Type::Int8 => "i8".into(),
        Type::UInt16 => "u16".into(),
        Type::Int16 => "i16".into(),
        Type::UInt32 => "u32".into(),
        Type::Int32 => "i32".into(),
        Type::UInt64 => "u64".into(),
        Type::Int64 => "i64".into(),
        Type::Float32 => "f32".into(),
        Type::Float64 => "f64".into(),
        Type::Boolean => "bool".into(),
        Type::String => "String".into(),
        Type::Bytes => "Vec<u8>".into(),
        Type::Timestamp => "SystemTime".into(),
        Type::Duration => "Duration".into(),
        Type::Object { name, .. } => format!("Arc<{name}>"),
        Type::Record { name, .. }
        | Type::Enum { name, .. }
        | Type::CallbackInterface { name, .. }
        | Type::Custom { name, .. } => name.clone(),
        Type::Box { inner_type } => ty(inner_type),
        Type::Optional { inner_type } => format!("Option<{}>", ty(inner_type)),
        Type::Sequence { inner_type } => format!("Vec<{}>", ty(inner_type)),
        Type::Set { inner_type } => format!("HashSet<{}>", ty(inner_type)),
        Type::Map { key_type, value_type } => {
            format!("HashMap<{}, {}>", ty(key_type), ty(value_type))
        }
    }
}

/// `(a: u32, b: String) -> bool`, with `async` and what it throws.
fn signature(
    inputs: &[FnParamMetadata],
    is_async: bool,
    returns: Option<&Type>,
    throws: Option<&Type>,
) -> String {
    let args: Vec<_> = inputs.iter().map(|p| format!("{}: {}", p.name, ty(&p.ty))).collect();
    let mut line = format!("({})", args.join(", "));
    if is_async {
        line.push_str(" async");
    }
    if let Some(r) = returns {
        line.push_str(&format!(" -> {}", ty(r)));
    }
    if let Some(e) = throws {
        line.push_str(&format!(" throws {}", ty(e)));
    }
    line
}

/// Every exported item, one line each.
fn lines(items: &[Metadata]) -> BTreeSet<String> {
    let mut out = BTreeSet::new();
    for item in items {
        match item {
            Metadata::Func(f) => {
                let s = signature(&f.inputs, f.is_async, f.return_type.as_ref(), f.throws.as_ref());
                out.insert(format!("fn {}{s}", f.name));
            }
            Metadata::Object(o) => {
                out.insert(format!("object {}", o.name));
            }
            Metadata::CallbackInterface(c) => {
                out.insert(format!("callback {}", c.name));
            }
            Metadata::Record(r) => {
                out.insert(format!("record {}", r.name));
                for f in &r.fields {
                    out.insert(format!("record {}.{}: {}", r.name, f.name, ty(&f.ty)));
                }
            }
            Metadata::Enum(e) => {
                out.insert(format!("enum {}", e.name));
                for v in &e.variants {
                    let fields: Vec<_> =
                        v.fields.iter().map(|f| format!("{}: {}", f.name, ty(&f.ty))).collect();
                    let fields = if fields.is_empty() {
                        String::new()
                    } else {
                        format!(" {{ {} }}", fields.join(", "))
                    };
                    out.insert(format!("enum {}::{}{fields}", e.name, v.name));
                }
            }
            Metadata::Constructor(c) => {
                let s = signature(&c.inputs, c.is_async, None, c.throws.as_ref());
                out.insert(format!("constructor {}::{}{s}", c.self_name, c.name));
            }
            Metadata::Method(m) => {
                let s = signature(&m.inputs, m.is_async, m.return_type.as_ref(), m.throws.as_ref());
                out.insert(format!("method {}.{}{s}", m.self_name, m.name));
            }
            Metadata::TraitMethod(m) => {
                let s = signature(&m.inputs, m.is_async, m.return_type.as_ref(), m.throws.as_ref());
                out.insert(format!("trait method {}.{}{s}", m.trait_name, m.name));
            }
            Metadata::CustomType(c) => {
                out.insert(format!("custom {}: {}", c.name, ty(&c.builtin)));
            }
            Metadata::Namespace(_)
            | Metadata::UdlFile(_)
            | Metadata::UniffiTrait(_)
            | Metadata::ObjectTraitImpl(_) => {}
        }
    }
    out
}

/// The library Cargo built with this test, every crate type of it: beside
/// the test, or (Cargo 1.100's layout, a folder per build of the package)
/// the newest in the folders beside the test's own.
fn built_library() -> PathBuf {
    let (prefix, suffix) = (std::env::consts::DLL_PREFIX, std::env::consts::DLL_SUFFIX);
    let name = format!("{prefix}deptheos_ffi{suffix}");
    let test = std::env::current_exe().unwrap();
    let beside = test.with_file_name(&name);
    if beside.exists() {
        return beside;
    }
    let package = test.ancestors().nth(3).expect("the package's build folder");
    let builds = std::fs::read_dir(package).unwrap().flatten();
    builds
        .map(|build| build.path().join("out").join(&name))
        .filter(|library| library.exists())
        .max_by_key(|library| library.metadata().and_then(|m| m.modified()).ok())
        .unwrap_or_else(|| {
            panic!("no {name} beside {} or under {}", test.display(), package.display())
        })
}

#[test]
fn surface_is_as_the_snapshot_records() {
    let library = built_library();
    let bytes = std::fs::read(&library).unwrap();
    let items = uniffi_bindgen::macro_metadata::extract_from_bytes(&bytes).unwrap();
    let ours: Vec<_> =
        items.into_iter().filter(|m| m.module_path().starts_with("deptheos_ffi")).collect();
    let text: String = lines(&ours).into_iter().map(|l| l + "\n").collect();
    assert!(text.contains("fn enabled_now("), "no metadata read from {}", library.display());
    let path = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/surface.snap");
    if std::env::var_os("DEPTHEOS_UPDATE_SNAPSHOT").is_some() {
        std::fs::write(&path, &text).unwrap();
        return;
    }
    // A Windows checkout may end its lines with CRLF.
    let recorded = std::fs::read_to_string(&path).unwrap_or_default().replace("\r\n", "\n");
    if recorded != text {
        let was: BTreeSet<_> = recorded.lines().collect();
        let now: BTreeSet<_> = text.lines().collect();
        let gone: Vec<_> = was.difference(&now).map(|l| format!("- {l}")).collect();
        let new: Vec<_> = now.difference(&was).map(|l| format!("+ {l}")).collect();
        panic!(
            "the bridge's surface differs from {}:\n{}\n{}\nIf meant, run \
             `DEPTHEOS_UPDATE_SNAPSHOT=1 cargo test -p deptheos_ffi --test surface`, \
             commit the snapshot, and build both phones (`just phones`).",
            path.display(),
            gone.join("\n"),
            new.join("\n"),
        );
    }
}
