//! The query DSL.
//!
//! **Kaus is not Elasticsearch on the wire.** A query is a tagged union
//! with a `type` field, not an object with one key naming the query:
//!
//! ```json
//! {"type": "match", "field": "title", "text": "hobbit"}
//! ```
//!
//! and *not* `{"match": {"title": "hobbit"}}`, which the server rejects
//! with 400 `missing field 'type'`. This is the single most common mistake
//! when porting from an Elasticsearch client, so this module gives you
//! constructors and never asks you to write the JSON.

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// A query. Serialises to the server's tagged form.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Query {
    MatchAll,
    MatchNone,
    Term {
        field: String,
        value: Value,
    },
    Terms {
        field: String,
        values: Vec<Value>,
    },
    Range {
        field: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        gt: Option<Value>,
        #[serde(skip_serializing_if = "Option::is_none")]
        gte: Option<Value>,
        #[serde(skip_serializing_if = "Option::is_none")]
        lt: Option<Value>,
        #[serde(skip_serializing_if = "Option::is_none")]
        lte: Option<Value>,
    },
    Exists {
        field: String,
    },
    #[serde(rename = "match")]
    Match {
        field: String,
        text: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        operator: Option<String>,
    },
    MultiMatch {
        fields: Vec<String>,
        text: String,
    },
    Phrase {
        field: String,
        text: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        slop: Option<u32>,
    },
    PhrasePrefix {
        field: String,
        text: String,
    },
    MatchBoolPrefix {
        field: String,
        text: String,
    },
    Prefix {
        field: String,
        value: String,
    },
    Fuzzy {
        field: String,
        value: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        fuzziness: Option<u32>,
    },
    Regexp {
        field: String,
        value: String,
    },
    Wildcard {
        field: String,
        value: String,
    },
    Bool {
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        must: Vec<Query>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        should: Vec<Query>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        must_not: Vec<Query>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        filter: Vec<Query>,
        #[serde(skip_serializing_if = "Option::is_none")]
        minimum_should_match: Option<u32>,
    },
    DisMax {
        queries: Vec<Query>,
        #[serde(skip_serializing_if = "Option::is_none")]
        tie_breaker: Option<f64>,
    },
    ConstScore {
        query: Box<Query>,
        score: f64,
    },
    Boost {
        query: Box<Query>,
        boost: f64,
    },
    ScriptScore {
        query: Box<Query>,
        script: String,
    },
    ScriptFilter {
        query: Box<Query>,
        script: String,
    },
    Knn {
        field: String,
        vector: Vec<f32>,
        k: usize,
    },
}

impl Query {
    pub fn term(field: impl Into<String>, value: impl Into<Value>) -> Query {
        Query::Term {
            field: field.into(),
            value: value.into(),
        }
    }
    pub fn terms(field: impl Into<String>, values: Vec<Value>) -> Query {
        Query::Terms {
            field: field.into(),
            values,
        }
    }
    pub fn exists(field: impl Into<String>) -> Query {
        Query::Exists {
            field: field.into(),
        }
    }
    pub fn match_(field: impl Into<String>, text: impl Into<String>) -> Query {
        Query::Match {
            field: field.into(),
            text: text.into(),
            operator: None,
        }
    }
    pub fn multi_match(fields: Vec<String>, text: impl Into<String>) -> Query {
        Query::MultiMatch {
            fields,
            text: text.into(),
        }
    }
    pub fn phrase(field: impl Into<String>, text: impl Into<String>) -> Query {
        Query::Phrase {
            field: field.into(),
            text: text.into(),
            slop: None,
        }
    }
    pub fn prefix(field: impl Into<String>, value: impl Into<String>) -> Query {
        Query::Prefix {
            field: field.into(),
            value: value.into(),
        }
    }
    pub fn fuzzy(field: impl Into<String>, value: impl Into<String>) -> Query {
        Query::Fuzzy {
            field: field.into(),
            value: value.into(),
            fuzziness: None,
        }
    }
    pub fn wildcard(field: impl Into<String>, value: impl Into<String>) -> Query {
        Query::Wildcard {
            field: field.into(),
            value: value.into(),
        }
    }
    pub fn regexp(field: impl Into<String>, value: impl Into<String>) -> Query {
        Query::Regexp {
            field: field.into(),
            value: value.into(),
        }
    }
    pub fn knn(field: impl Into<String>, vector: Vec<f32>, k: usize) -> Query {
        Query::Knn {
            field: field.into(),
            vector,
            k,
        }
    }
    /// A range with only a lower bound; chain the setters for the rest.
    pub fn range(field: impl Into<String>) -> Query {
        Query::Range {
            field: field.into(),
            gt: None,
            gte: None,
            lt: None,
            lte: None,
        }
    }
    pub fn gte(mut self, v: impl Into<Value>) -> Query {
        if let Query::Range { ref mut gte, .. } = self {
            *gte = Some(v.into());
        }
        self
    }
    pub fn lte(mut self, v: impl Into<Value>) -> Query {
        if let Query::Range { ref mut lte, .. } = self {
            *lte = Some(v.into());
        }
        self
    }
    pub fn gt(mut self, v: impl Into<Value>) -> Query {
        if let Query::Range { ref mut gt, .. } = self {
            *gt = Some(v.into());
        }
        self
    }
    pub fn lt(mut self, v: impl Into<Value>) -> Query {
        if let Query::Range { ref mut lt, .. } = self {
            *lt = Some(v.into());
        }
        self
    }
    /// Wrap in a boost.
    pub fn boost(self, boost: f64) -> Query {
        Query::Boost {
            query: Box::new(self),
            boost,
        }
    }
}

/// A `bool` query, built up a clause at a time.
#[derive(Debug, Clone, Default)]
pub struct Bool {
    must: Vec<Query>,
    should: Vec<Query>,
    must_not: Vec<Query>,
    filter: Vec<Query>,
    minimum_should_match: Option<u32>,
}

impl Bool {
    pub fn new() -> Bool {
        Bool::default()
    }
    pub fn must(mut self, q: Query) -> Bool {
        self.must.push(q);
        self
    }
    pub fn should(mut self, q: Query) -> Bool {
        self.should.push(q);
        self
    }
    pub fn must_not(mut self, q: Query) -> Bool {
        self.must_not.push(q);
        self
    }
    /// A clause that filters without contributing to the score.
    pub fn filter(mut self, q: Query) -> Bool {
        self.filter.push(q);
        self
    }
    pub fn minimum_should_match(mut self, n: u32) -> Bool {
        self.minimum_should_match = Some(n);
        self
    }
    pub fn build(self) -> Query {
        Query::Bool {
            must: self.must,
            should: self.should,
            must_not: self.must_not,
            filter: self.filter,
            minimum_should_match: self.minimum_should_match,
        }
    }
}

impl From<Bool> for Query {
    fn from(b: Bool) -> Query {
        b.build()
    }
}
