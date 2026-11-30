//! The lookup tables the shaders read: on the CPU, shared by the constants
//! that read them.

use std::ops::Deref;
use std::sync::Arc;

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
