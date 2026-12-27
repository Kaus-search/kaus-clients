//! The query DSL.
//!
//! **Wagon is not Elasticsearch on the wire.** A query is a tagged union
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

/// Edit distance. A fixed number of edits, or tiered by term length.
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(untagged)]
pub enum Fuzziness {
    Exact(u8),
    Auto { low: usize, high: usize },
}

/// One field of a `multi_match`, with its weight.
///
/// The wire shape this client sends is an object: `multi_match` sends
/// `[{"field": "title", "boost": 2.0}]`. It once sent `["title"]`, which
/// every server before 1.7.0 refused with *invalid type: string, expected
/// struct FieldBoost* -- so no `multi_match` it built ever ran.
///
/// From 1.7.0 the server also accepts `"title"` and `"body^2"`, the
/// Elasticsearch spelling. This client keeps sending the object anyway: it
/// is the only one of the three forms that round-trips a field name
/// containing a caret, and it is what every supported server understands.
/// [`FieldBoost::from`] takes a `&str` so the common case stays short.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct FieldBoost {
    pub field: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub boost: Option<f32>,
}

impl FieldBoost {
    pub fn new(field: impl Into<String>) -> FieldBoost {
        FieldBoost {
            field: field.into(),
            boost: None,
        }
    }
    pub fn boost(mut self, b: f32) -> FieldBoost {
        self.boost = Some(b);
        self
    }
}

impl From<&str> for FieldBoost {
    fn from(f: &str) -> FieldBoost {
        FieldBoost::new(f)
    }
}

impl From<String> for FieldBoost {
    fn from(f: String) -> FieldBoost {
        FieldBoost::new(f)
    }
}

/// How a `script_score` combines its expression with the inner score.
#[derive(Debug, Clone, Copy, PartialEq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ScoreMode {
    #[default]
    Replace,
    Multiply,
    Sum,
    Min,
    Max,
}

/// A query. Serialises to the server's tagged form.
///
/// Every variant and every field here is the server's, name for name. An
/// earlier version of this enum guessed at several of them -- `regexp` and
/// `wildcard` carried `value` where the server wants `pattern`,
/// `script_score` and `script_filter` carried `script` where it wants
/// `expr`, `const_score` carried `score` where it wants `boost`, and
/// `multi_match` carried a list of strings where it wants objects. Four of
/// those were a 400 on every call. `const_score` was worse: an unread key
/// is dropped, so it returned 200 and scored every hit 1.0 whatever you
/// asked for.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Query {
    MatchAll,
    MatchNone,
    Term {
        field: String,
        value: Value,
        /// Match the field's folded form. Needs a keyword declared
        /// `"lowercase": true`; a `text` field is already folded by its
        /// analyzer. Asking for it on an unfolded keyword is refused by
        /// name rather than answered case-sensitively.
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        case_insensitive: bool,
    },
    Terms {
        field: String,
        values: Vec<Value>,
    },
    Range {
        field: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        gte: Option<Value>,
        #[serde(skip_serializing_if = "Option::is_none")]
        gt: Option<Value>,
        #[serde(skip_serializing_if = "Option::is_none")]
        lte: Option<Value>,
        #[serde(skip_serializing_if = "Option::is_none")]
        lt: Option<Value>,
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
        #[serde(skip_serializing_if = "Option::is_none")]
        fuzziness: Option<Fuzziness>,
        #[serde(skip_serializing_if = "Option::is_none")]
        boost: Option<f32>,
    },
    MultiMatch {
        fields: Vec<FieldBoost>,
        text: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        operator: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        fuzziness: Option<Fuzziness>,
        #[serde(skip_serializing_if = "Option::is_none")]
        tie_breaker: Option<f32>,
    },
    Phrase {
        field: String,
        text: String,
        #[serde(default, skip_serializing_if = "is_zero")]
        slop: u32,
        #[serde(skip_serializing_if = "Option::is_none")]
        boost: Option<f32>,
    },
    PhrasePrefix {
        field: String,
        text: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        boost: Option<f32>,
    },
    MatchBoolPrefix {
        field: String,
        text: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        operator: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        fuzziness: Option<Fuzziness>,
        #[serde(skip_serializing_if = "Option::is_none")]
        minimum_should_match: Option<i32>,
        #[serde(skip_serializing_if = "Option::is_none")]
        boost: Option<f32>,
    },
    DisMax {
        queries: Vec<Query>,
        #[serde(skip_serializing_if = "Option::is_none")]
        tie_breaker: Option<f32>,
        #[serde(skip_serializing_if = "Option::is_none")]
        boost: Option<f32>,
    },
    Prefix {
        field: String,
        value: String,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        case_insensitive: bool,
    },
    Fuzzy {
        field: String,
        value: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        fuzziness: Option<Fuzziness>,
        #[serde(skip_serializing_if = "Option::is_none")]
        transpositions: Option<bool>,
    },
    /// The key is `pattern`, not `value`.
    Regexp {
        field: String,
        pattern: String,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        case_insensitive: bool,
    },
    /// The key is `pattern`, not `value`.
    Wildcard {
        field: String,
        pattern: String,
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        case_insensitive: bool,
    },
    Bool {
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        must: Vec<Query>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        should: Vec<Query>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        filter: Vec<Query>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        must_not: Vec<Query>,
        #[serde(skip_serializing_if = "Option::is_none")]
        minimum_should_match: Option<i32>,
    },
    /// The constant is `boost`, not `score`.
    ConstScore {
        query: Box<Query>,
        #[serde(skip_serializing_if = "Option::is_none")]
        boost: Option<f32>,
    },
    Boost {
        query: Box<Query>,
        boost: f32,
    },
    /// The expression is `expr`, not `script`.
    ScriptScore {
        query: Box<Query>,
        expr: String,
        #[serde(default, skip_serializing_if = "is_default_mode")]
        mode: ScoreMode,
        #[serde(skip_serializing_if = "Option::is_none")]
        min_score: Option<f32>,
    },
    /// The expression is `expr`, not `script`.
    ScriptFilter {
        query: Box<Query>,
        expr: String,
    },
    Knn {
        field: String,
        vector: Vec<f32>,
        k: usize,
    },
}

fn is_zero(n: &u32) -> bool {
    *n == 0
}

fn is_default_mode(m: &ScoreMode) -> bool {
    matches!(m, ScoreMode::Replace)
}

impl Query {
    pub fn term(field: impl Into<String>, value: impl Into<Value>) -> Query {
        Query::Term {
            field: field.into(),
            value: value.into(),
            case_insensitive: false,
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
            fuzziness: None,
            boost: None,
        }
    }
    /// Across several fields. A `&str` converts into a [`FieldBoost`], so
    /// `vec!["title".into(), FieldBoost::new("body").boost(0.5)]` works.
    pub fn multi_match(fields: Vec<FieldBoost>, text: impl Into<String>) -> Query {
        Query::MultiMatch {
            fields,
            text: text.into(),
            operator: None,
            fuzziness: None,
            tie_breaker: None,
        }
    }
    pub fn phrase(field: impl Into<String>, text: impl Into<String>) -> Query {
        Query::Phrase {
            field: field.into(),
            text: text.into(),
            slop: 0,
            boost: None,
        }
    }
    pub fn phrase_prefix(field: impl Into<String>, text: impl Into<String>) -> Query {
        Query::PhrasePrefix {
            field: field.into(),
            text: text.into(),
            boost: None,
        }
    }
    pub fn match_bool_prefix(field: impl Into<String>, text: impl Into<String>) -> Query {
        Query::MatchBoolPrefix {
            field: field.into(),
            text: text.into(),
            operator: None,
            fuzziness: None,
            minimum_should_match: None,
            boost: None,
        }
    }
    pub fn dis_max(queries: Vec<Query>) -> Query {
        Query::DisMax {
            queries,
            tie_breaker: None,
            boost: None,
        }
    }
    pub fn prefix(field: impl Into<String>, value: impl Into<String>) -> Query {
        Query::Prefix {
            field: field.into(),
            value: value.into(),
            case_insensitive: false,
        }
    }
    pub fn fuzzy(field: impl Into<String>, value: impl Into<String>) -> Query {
        Query::Fuzzy {
            field: field.into(),
            value: value.into(),
            fuzziness: None,
            transpositions: None,
        }
    }
    pub fn wildcard(field: impl Into<String>, pattern: impl Into<String>) -> Query {
        Query::Wildcard {
            field: field.into(),
            pattern: pattern.into(),
            case_insensitive: false,
        }
    }
    pub fn regexp(field: impl Into<String>, pattern: impl Into<String>) -> Query {
        Query::Regexp {
            field: field.into(),
            pattern: pattern.into(),
            case_insensitive: false,
        }
    }
    pub fn knn(field: impl Into<String>, vector: Vec<f32>, k: usize) -> Query {
        Query::Knn {
            field: field.into(),
            vector,
            k,
        }
    }
    /// A range with no bounds; chain `gte`, `gt`, `lte` and `lt`.
    pub fn range(field: impl Into<String>) -> Query {
        Query::Range {
            field: field.into(),
            gt: None,
            gte: None,
            lt: None,
            lte: None,
        }
    }
    /// Score every match the same. The constant goes on the wire as
    /// `boost`; `None` means 1.0.
    pub fn const_score(self, score: Option<f32>) -> Query {
        Query::ConstScore {
            query: Box::new(self),
            boost: score,
        }
    }
    /// Score with a ranking expression, which may read counters.
    pub fn script_score(self, expr: impl Into<String>) -> Query {
        Query::ScriptScore {
            query: Box::new(self),
            expr: expr.into(),
            mode: ScoreMode::Replace,
            min_score: None,
        }
    }
    /// Keep only the documents an expression accepts.
    pub fn script_filter(self, expr: impl Into<String>) -> Query {
        Query::ScriptFilter {
            query: Box::new(self),
            expr: expr.into(),
        }
    }

    // ------------------------------------------------------- chained options --
    //
    // Each sets the field on the variants that have it and is a no-op on the
    // rest, so they compose without a match at the call site.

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
    /// `"or"` (the default) or `"and"`.
    pub fn operator(mut self, op: impl Into<String>) -> Query {
        let op = op.into();
        match self {
            Query::Match {
                ref mut operator, ..
            }
            | Query::MultiMatch {
                ref mut operator, ..
            }
            | Query::MatchBoolPrefix {
                ref mut operator, ..
            } => *operator = Some(op),
            _ => {}
        }
        self
    }
    /// A fixed edit distance.
    pub fn fuzziness(self, edits: u8) -> Query {
        self.set_fuzziness(Fuzziness::Exact(edits))
    }
    /// Edit distance tiered by term length: 0 below `low`, 1 below `high`,
    /// 2 at or above.
    pub fn fuzziness_auto(self, low: usize, high: usize) -> Query {
        self.set_fuzziness(Fuzziness::Auto { low, high })
    }
    fn set_fuzziness(mut self, f: Fuzziness) -> Query {
        match self {
            Query::Match {
                ref mut fuzziness, ..
            }
            | Query::MultiMatch {
                ref mut fuzziness, ..
            }
            | Query::MatchBoolPrefix {
                ref mut fuzziness, ..
            }
            | Query::Fuzzy {
                ref mut fuzziness, ..
            } => *fuzziness = Some(f),
            _ => {}
        }
        self
    }
    /// Allow swapped adjacent characters, for `fuzzy`.
    pub fn transpositions(mut self, on: bool) -> Query {
        if let Query::Fuzzy {
            ref mut transpositions,
            ..
        } = self
        {
            *transpositions = Some(on);
        }
        self
    }
    /// Match the field's folded form, for `term`, `prefix`, `regexp` and
    /// `wildcard`. Needs a keyword declared `"lowercase": true`.
    pub fn case_insensitive(mut self, on: bool) -> Query {
        match self {
            Query::Term {
                ref mut case_insensitive,
                ..
            }
            | Query::Prefix {
                ref mut case_insensitive,
                ..
            }
            | Query::Regexp {
                ref mut case_insensitive,
                ..
            }
            | Query::Wildcard {
                ref mut case_insensitive,
                ..
            } => *case_insensitive = on,
            _ => {}
        }
        self
    }
    /// Allowed distance between phrase terms.
    pub fn slop(mut self, n: u32) -> Query {
        if let Query::Phrase { ref mut slop, .. } = self {
            *slop = n;
        }
        self
    }
    /// How much the non-best clause of a `multi_match` or `dis_max`
    /// contributes.
    pub fn tie_breaker(mut self, t: f32) -> Query {
        match self {
            Query::MultiMatch {
                ref mut tie_breaker,
                ..
            }
            | Query::DisMax {
                ref mut tie_breaker,
                ..
            } => *tie_breaker = Some(t),
            _ => {}
        }
        self
    }
    pub fn minimum_should_match(mut self, n: i32) -> Query {
        match self {
            Query::Bool {
                ref mut minimum_should_match,
                ..
            }
            | Query::MatchBoolPrefix {
                ref mut minimum_should_match,
                ..
            } => *minimum_should_match = Some(n),
            _ => {}
        }
        self
    }
    /// How a `script_score` combines its expression with the inner score.
    pub fn mode(mut self, m: ScoreMode) -> Query {
        if let Query::ScriptScore { ref mut mode, .. } = self {
            *mode = m;
        }
        self
    }
    /// Drop hits a `script_score` scores below this.
    pub fn min_score(mut self, s: f32) -> Query {
        if let Query::ScriptScore {
            ref mut min_score, ..
        } = self
        {
            *min_score = Some(s);
        }
        self
    }
    /// Set the clause's own weight where it has one, and otherwise wrap it
    /// in a `boost` query, which is the same thing for any clause.
    pub fn boost(mut self, b: f32) -> Query {
        match self {
            Query::Match { ref mut boost, .. }
            | Query::Phrase { ref mut boost, .. }
            | Query::PhrasePrefix { ref mut boost, .. }
            | Query::MatchBoolPrefix { ref mut boost, .. }
            | Query::DisMax { ref mut boost, .. }
            | Query::ConstScore { ref mut boost, .. } => {
                *boost = Some(b);
                self
            }
            Query::Boost { ref mut boost, .. } => {
                *boost = b;
                self
            }
            other => Query::Boost {
                query: Box::new(other),
                boost: b,
            },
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
    minimum_should_match: Option<i32>,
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
    /// Negative counts from the clause total, as Elasticsearch does.
    pub fn minimum_should_match(mut self, n: i32) -> Bool {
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
