//! The lookup tables the shaders read: on the CPU, shared by the constants
//! that read them ([`Table`]), and their buffers on the GPU, kept between
//! draws ([`KeptTables`]).

use std::collections::HashMap;
use std::ops::Deref;
use std::sync::Arc;

use deptheos_gpu::GpuContext;

/// One table, shared by its clones. Equal tables hold the same bits; a
/// table and its clone are found equal without reading them.
#[derive(Clone, Debug, Default)]
pub(crate) struct Table(Arc<[f32]>);

impl Table {
    fn bits(&self) -> &[u32] {
        bytemuck::cast_slice(&self.0)
    }
}

impl Deref for Table {
    type Target = [f32];

    fn deref(&self) -> &[f32] {
        &self.0
    }
}

impl From<Vec<f32>> for Table {
    fn from(values: Vec<f32>) -> Self {
        Self(values.into())
    }
}

impl From<&[f32]> for Table {
    fn from(values: &[f32]) -> Self {
        Self(values.into())
    }
}

impl PartialEq for Table {
    fn eq(&self, other: &Self) -> bool {
        Arc::ptr_eq(&self.0, &other.0) || self.bits() == other.bits()
    }
}

/// The buffer of each table last drawn with, by its label: a draw uploads
/// only the tables that changed. A buffer is never written again, so a
/// draw in flight still reads its own.
#[derive(Default)]
pub struct KeptTables(HashMap<&'static str, (Table, wgpu::Buffer)>);

impl KeptTables {
    /// `table`'s buffer. Every empty table has one placeholder, so it
    /// doesn't take the place of a full one with its label.
    pub(super) fn buffer(
        &mut self,
        ctx: &GpuContext,
        table: &Table,
        label: &'static str,
    ) -> wgpu::Buffer {
        let label = if table.is_empty() { "no_table" } else { label };
        if let Some((held, buffer)) = self.0.get(label)
            && held == table
        {
            return buffer.clone();
        }
        let buffer = super::lut_buffer(ctx, table, label);
        self.0.insert(label, (table.clone(), buffer.clone()));
        buffer
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// An equal table keeps its buffer, another gets its own, and an empty
    /// one between them takes neither's place.
    #[test]
    fn a_tables_buffer_is_kept_until_it_changes() {
        let Some(ctx) = GpuContext::new_or_skip() else { return };
        let mut kept = KeptTables::default();
        let table = Table::from(vec![1.0, 2.0]);
        let first = kept.buffer(&ctx, &table, "a");
        kept.buffer(&ctx, &Table::default(), "a");
        assert!(kept.buffer(&ctx, &Table::from(vec![1.0, 2.0]), "a") == first);
        assert!(kept.buffer(&ctx, &table, "b") != first, "another label's");
        assert!(kept.buffer(&ctx, &Table::from(vec![1.0, 3.0]), "a") != first);
        ctx.check().unwrap();
    }
}
