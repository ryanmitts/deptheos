//! Shader composition (naga_oil) and the device's programs: modules
//! composed with the format-dependent shader defs, and each stacker's
//! pipelines built once per device.

use std::any::{Any, TypeId};
use std::collections::HashMap;
use std::sync::Arc;

use naga_oil::compose::{Composer, NagaModuleDescriptor, ShaderDefValue};

use super::GpuContext;

impl GpuContext {
    /// Validation capabilities for composition: without the 16-bit-norm
    /// capability naga_oil rejects the upload's rgba16unorm target even on
    /// a device that supports it.
    fn naga_capabilities(&self) -> wgpu::naga::valid::Capabilities {
        let mut caps = wgpu::naga::valid::Capabilities::default();
        if self.format_support.rgba16unorm_storage {
            caps |= wgpu::naga::valid::Capabilities::STORAGE_TEXTURE_16BIT_NORM_FORMATS;
        }
        caps
    }

    /// Shader defs evaluated by `#ifdef` blocks, derived from format support.
    fn shader_defs(&self) -> HashMap<String, ShaderDefValue> {
        let mut defs = HashMap::new();
        if self.format_support.rgba16unorm_storage {
            defs.insert("SOURCE_RGBA16UNORM".into(), ShaderDefValue::Bool(true));
        }
        if self.format_support.r8_storage {
            defs.insert("MAP_R8".into(), ShaderDefValue::Bool(true));
        }
        defs
    }

    /// The one `T` on this device, built by `make` on first ask: a
    /// stacker's pipelines, tens of milliseconds to compile. Every user
    /// shares it, so `T` holds only what never changes. Two threads asking
    /// at once may both build it; the first stored is kept.
    pub fn programs<T: Any + Send + Sync>(&self, make: impl FnOnce(&Self) -> T) -> Arc<T> {
        let key = TypeId::of::<T>();
        let made = |p: &Arc<dyn Any + Send + Sync>| {
            Arc::clone(p).downcast::<T>().expect("stored under its own TypeId")
        };
        if let Some(p) = self.programs.lock().unwrap_or_else(|e| e.into_inner()).get(&key) {
            return made(p);
        }
        // Built outside the lock: compiling takes long, and `make` may ask
        // for programs of its own.
        let built: Arc<dyn Any + Send + Sync> = Arc::new(make(self));
        let mut programs = self.programs.lock().unwrap_or_else(|e| e.into_inner());
        made(programs.entry(key).or_insert(built))
    }

    /// Create a shader module, evaluating `#ifdef` blocks against GPU format
    /// support (SOURCE_RGBA16UNORM, MAP_R8).
    pub fn create_shader_module(&self, source: &str, label: &str) -> wgpu::ShaderModule {
        self.create_shader_module_composed(source, label, &[])
    }

    /// [`Self::create_shader_module`] with `defs` defined as well, for a
    /// shader compiled in more than one variant on the same device.
    pub fn create_shader_module_with(
        &self,
        source: &str,
        label: &str,
        defs: &[&str],
    ) -> wgpu::ShaderModule {
        let mut all = self.shader_defs();
        for def in defs {
            all.insert((*def).into(), ShaderDefValue::Bool(true));
        }
        self.create_module(
            compose_module(source, label, &[], &all, self.naga_capabilities()),
            label,
        )
    }

    /// [`Self::create_shader_module`] with `shared_modules` (source, virtual
    /// path) registered for `#import`, named by their `#define_import_path`.
    pub fn create_shader_module_composed(
        &self,
        source: &str,
        label: &str,
        shared_modules: &[(&str, &str)],
    ) -> wgpu::ShaderModule {
        let module = compose_module(
            source,
            label,
            shared_modules,
            &self.shader_defs(),
            self.naga_capabilities(),
        );
        self.create_module(module, label)
    }

    /// The device's module for a composed `module`.
    fn create_module(&self, module: wgpu::naga::Module, label: &str) -> wgpu::ShaderModule {
        // naga's loop guard keeps Metal from unrolling loops; without it
        // the output is the same, and faster. Bounds checks stay on.
        let checks = wgpu::ShaderRuntimeChecks {
            force_loop_bounding: false,
            ..wgpu::ShaderRuntimeChecks::checked()
        };
        // SAFETY: `force_loop_bounding: false` requires that no shader can
        // loop forever. Ours are all counted `for` loops whose bounds come
        // from constants, uniforms or texture sizes; keep it that way (no
        // data-dependent `loop`/`while`) for anything composed here.
        unsafe {
            self.device.create_shader_module_trusted(
                wgpu::ShaderModuleDescriptor {
                    label: Some(label),
                    source: wgpu::ShaderSource::Naga(std::borrow::Cow::Owned(module)),
                },
                checks,
            )
        }
    }
}

/// Compose `source` with `shared_modules` into one naga module against
/// `defs`. Panics on an error: the sources are built in, so it is a bug.
fn compose_module(
    source: &str,
    label: &str,
    shared_modules: &[(&str, &str)],
    defs: &HashMap<String, ShaderDefValue>,
    caps: wgpu::naga::valid::Capabilities,
) -> wgpu::naga::Module {
    let mut composer = Composer::default().with_capabilities(caps);
    for (module_source, path) in shared_modules {
        composer
            .add_composable_module(naga_oil::compose::ComposableModuleDescriptor {
                source: module_source,
                file_path: path,
                shader_defs: defs.clone(),
                ..Default::default()
            })
            .unwrap_or_else(|e| panic!("Failed to add shared shader '{path}': {e:?}"));
    }
    composer
        .make_naga_module(NagaModuleDescriptor {
            source,
            file_path: label,
            shader_defs: defs.clone(),
            ..Default::default()
        })
        .unwrap_or_else(|e| panic!("Shader composition failed for '{label}': {e:?}"))
}

#[cfg(test)]
mod tests {
    use std::path::{Path, PathBuf};

    fn wgsl_files(dir: &Path, found: &mut Vec<PathBuf>) {
        for entry in std::fs::read_dir(dir).unwrap().flatten() {
            let path = entry.path();
            if path.is_dir() && !path.ends_with("target") {
                wgsl_files(&path, found);
            } else if path.extension().is_some_and(|e| e == "wgsl") {
                found.push(path);
            }
        }
    }

    /// `source` without its comments, `/* */` ones nested as WGSL nests
    /// them, line breaks kept so line numbers stay.
    fn code_of(source: &str) -> String {
        let (mut code, mut depth, mut chars) = (String::new(), 0, source.chars().peekable());
        while let Some(c) = chars.next() {
            match (c, chars.peek()) {
                ('/', Some('*')) => {
                    chars.next();
                    depth += 1;
                }
                ('*', Some('/')) if depth > 0 => {
                    chars.next();
                    depth -= 1;
                }
                ('/', Some('/')) if depth == 0 => {
                    while chars.peek().is_some_and(|&c| c != '\n') {
                        chars.next();
                    }
                }
                ('\n', _) => code.push('\n'),
                _ if depth == 0 => code.push(c),
                _ => {}
            }
        }
        code
    }

    /// Why `code` could loop on data, if it could: a `while`, a `loop`, or
    /// a `for` with no condition. Only its syntax is read: a `for`'s
    /// bounds are the author's to keep to constants, uniforms or sizes.
    fn unbounded(code: &str) -> Option<String> {
        let is_word = |c: char| c.is_alphanumeric() || c == '_';
        for (n, line) in code.lines().enumerate() {
            if let Some(word) = line.split(|c| !is_word(c)).find(|w| *w == "while" || *w == "loop")
            {
                return Some(format!("{}: a `{word}`", n + 1));
            }
        }
        let mut rest = code;
        while let Some(at) = rest.find("for") {
            let before = rest[..at].chars().next_back();
            let after = rest[at + 3..].trim_start();
            rest = &rest[at + 3..];
            if before.is_some_and(is_word) || !after.starts_with('(') {
                continue;
            }
            // To the `)` that closes the header, past calls inside it.
            let mut depth = 0;
            let close = after.char_indices().find_map(|(i, c)| {
                depth += match c {
                    '(' => 1,
                    ')' => -1,
                    _ => 0,
                };
                (depth == 0).then_some(i)
            });
            let header = &after[1..close.unwrap_or(after.len())];
            if header.split(';').nth(1).is_none_or(|condition| condition.trim().is_empty()) {
                let line = code.len() - rest.len();
                let n = code[..line].matches('\n').count() + 1;
                return Some(format!("{n}: a `for` with no condition"));
            }
        }
        None
    }

    #[test]
    fn the_loop_check_reads_past_comments_and_finds_open_loops() {
        assert_eq!(unbounded(&code_of("// while\n/* loop /* nested */ while */ let a = 1;")), None);
        assert!(unbounded(&code_of("for (var i = 0u; i < 4u; i++) {}")).is_none());
        assert!(unbounded(&code_of("for (var y = u32(floor(a)); f32(y) < b; y++) {}")).is_none());
        assert!(unbounded(&code_of("/* x */\nfor (;;) { break; }")).unwrap().starts_with("2:"));
        assert!(unbounded(&code_of("loop { break; }")).is_some());
        assert!(unbounded(&code_of("let format = 1; let loops_ = 2;")).is_none());
    }

    /// `create_module` drops naga's loop guard, so no shader may loop on
    /// data: every loop is a `for` with a condition.
    #[test]
    fn no_shader_has_a_while_or_a_loop() {
        let crates = Path::new(env!("CARGO_MANIFEST_DIR")).parent().unwrap();
        let mut files = Vec::new();
        wgsl_files(crates, &mut files);
        assert!(files.len() > 10, "found {} shaders", files.len());
        for file in files {
            let source = std::fs::read_to_string(&file).unwrap();
            if let Some(why) = unbounded(&code_of(&source)) {
                panic!("{}:{why}", file.display());
            }
        }
    }
}
