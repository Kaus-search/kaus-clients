//! Write operations: updates, counters, and bulk.
//!
//! Each of these is a tagged union on the wire, and each has a shape that
//! an Elasticsearch habit gets wrong.

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// One step of an update.
///
/// An update is a list of these, **not** a replacement document. Sending a
/// document where the server wants `ops` is a 400.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum UpdateOp {
    Set {
        field: String,
        value: Value,
    },
    SetIfAbsent {
        field: String,
        value: Value,
    },
    Unset {
        field: String,
    },
    Incr {
        field: String,
        by: f64,
    },
    AppendUnique {
        field: String,
        values: Vec<Value>,
    },
    RemoveValues {
        field: String,
        values: Vec<Value>,
    },
    /// Keep at most `max` values, dropping from the front.
    Trim {
        field: String,
        max: usize,
    },
}

impl UpdateOp {
    pub fn set(field: impl Into<String>, value: impl Into<Value>) -> UpdateOp {
        UpdateOp::Set {
            field: field.into(),
            value: value.into(),
        }
    }
    pub fn set_if_absent(field: impl Into<String>, value: impl Into<Value>) -> UpdateOp {
        UpdateOp::SetIfAbsent {
            field: field.into(),
            value: value.into(),
        }
    }
    pub fn unset(field: impl Into<String>) -> UpdateOp {
        UpdateOp::Unset {
            field: field.into(),
        }
    }
    pub fn incr(field: impl Into<String>, by: f64) -> UpdateOp {
        UpdateOp::Incr {
            field: field.into(),
            by,
        }
    }
    pub fn append_unique(field: impl Into<String>, values: Vec<Value>) -> UpdateOp {
        UpdateOp::AppendUnique {
            field: field.into(),
            values,
        }
    }
    pub fn remove_values(field: impl Into<String>, values: Vec<Value>) -> UpdateOp {
        UpdateOp::RemoveValues {
            field: field.into(),
            values,
        }
    }
    pub fn trim(field: impl Into<String>, max: usize) -> UpdateOp {
        UpdateOp::Trim {
            field: field.into(),
            max,
        }
    }
}

/// One step of a counter write.
///
/// Note the shapes differ: `set` and `incr` carry a single number, while
/// the set operations carry a list under `values`. Getting that wrong is a
/// 400 with a message about a missing field.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum CounterOp {
    Set { name: String, value: f64 },
    Incr { name: String, by: f64 },
    AddToSet { name: String, values: Vec<i64> },
    RemoveFromSet { name: String, values: Vec<i64> },
}

impl CounterOp {
    pub fn set(name: impl Into<String>, value: f64) -> CounterOp {
        CounterOp::Set {
            name: name.into(),
            value,
        }
    }
    pub fn incr(name: impl Into<String>, by: f64) -> CounterOp {
        CounterOp::Incr {
            name: name.into(),
            by,
        }
    }
    pub fn add_to_set(name: impl Into<String>, values: Vec<i64>) -> CounterOp {
        CounterOp::AddToSet {
            name: name.into(),
            values,
        }
    }
    pub fn remove_from_set(name: impl Into<String>, values: Vec<i64>) -> CounterOp {
        CounterOp::RemoveFromSet {
            name: name.into(),
            values,
        }
    }
}

/// One line of a bulk request.
///
/// **A bulk body is one tagged object per line**, not the action/source
/// pair Elasticsearch uses. This:
///
/// ```json
/// {"op":"index","doc":{"id":"1","title":"a"}}
/// ```
///
/// not this:
///
/// ```json
/// {"index":{"_id":"1"}}
/// {"title":"a"}
/// ```
///
/// The second form fails every line with `missing field 'op'`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
pub enum BulkOp {
    Index {
        doc: Value,
        #[serde(skip_serializing_if = "Option::is_none")]
        if_version: Option<u64>,
    },
    Update {
        id: String,
        ops: Vec<UpdateOp>,
        #[serde(skip_serializing_if = "Option::is_none")]
        upsert: Option<Value>,
    },
    Delete {
        id: String,
    },
    Counters {
        id: String,
        ops: Vec<CounterOp>,
    },
    DeleteByQuery {
        query: crate::query::Query,
    },
    DocPut {
        id: String,
        doc: Value,
    },
    DocDelete {
        id: String,
    },
}

impl BulkOp {
    pub fn index(doc: impl Serialize) -> BulkOp {
        BulkOp::Index {
            doc: serde_json::to_value(doc).unwrap_or(Value::Null),
            if_version: None,
        }
    }
    pub fn update(id: impl Into<String>, ops: Vec<UpdateOp>) -> BulkOp {
        BulkOp::Update {
            id: id.into(),
            ops,
            upsert: None,
        }
    }
    pub fn delete(id: impl Into<String>) -> BulkOp {
        BulkOp::Delete { id: id.into() }
    }
    pub fn counters(id: impl Into<String>, ops: Vec<CounterOp>) -> BulkOp {
        BulkOp::Counters { id: id.into(), ops }
    }
}
