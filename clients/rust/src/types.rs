//! Request and response shapes.

use crate::query::Query;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeMap;

/// A field in an index schema.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Field {
    pub name: String,
    pub r#type: String,
    /// Returned in a hit's `source`. `None` leaves the server's default,
    /// which is **true**.
    ///
    /// An `Option`, not a `bool`, because the server's default is true and
    /// `false` is the only value worth sending. As a plain `bool` skipped
    /// when false this was unsendable in either direction: setting it true
    /// omitted it and got true anyway, and leaving it false also omitted it
    /// and still got true.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stored: Option<bool>,
    /// Searchable. `None` leaves the server's default, which is **true**.
    ///
    /// `Some(false)` with `fast` is how you get a column you can sort,
    /// aggregate and rank on without paying to put it in the inverted
    /// index.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub indexed: Option<bool>,
    /// Required for sorting, aggregating or ranking on this field. A query
    /// that sorts on a field without it is refused.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub fast: bool,
    /// Whether the field accepts an array.
    ///
    /// Without it, indexing `["a","b"]` is a 400: *field `tags` is not
    /// multi-valued but got an array*. A dense vector is implicitly multi
    /// and must not set this.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub multi: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub analyzer: Option<String>,
    /// Index a folded copy of a `keyword`, which is what every
    /// `case_insensitive` query looks in. Without it, asking for one is
    /// refused by name rather than answered case-sensitively.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub lowercase: bool,
    /// Term positions, for a `text` field. Required by `phrase` and
    /// `phrase_prefix`; the server refuses them without it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub positions: Option<bool>,
    /// Index shingles and an edge-ngram copy, for search-as-you-type.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub search_as_you_type: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub dims: Option<usize>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub similarity: Option<String>,
}

impl Field {
    pub fn new(name: impl Into<String>, r#type: impl Into<String>) -> Field {
        Field {
            name: name.into(),
            r#type: r#type.into(),
            stored: None,
            indexed: None,
            fast: false,
            multi: false,
            analyzer: None,
            lowercase: false,
            positions: None,
            search_as_you_type: false,
            dims: None,
            similarity: None,
        }
    }
    /// Set whether the field comes back in `source`. The server stores it
    /// unless you pass `false`.
    pub fn stored(mut self, stored: bool) -> Field {
        self.stored = Some(stored);
        self
    }
    /// Set whether the field is searchable. The server indexes it unless
    /// you pass `false`.
    pub fn indexed(mut self, indexed: bool) -> Field {
        self.indexed = Some(indexed);
        self
    }
    /// Make the field usable for sorting, aggregating and ranking.
    pub fn fast(mut self) -> Field {
        self.fast = true;
        self
    }
    /// Let the field hold an array of values.
    pub fn multi(mut self) -> Field {
        self.multi = true;
        self
    }
    pub fn analyzer(mut self, a: impl Into<String>) -> Field {
        self.analyzer = Some(a.into());
        self
    }
    /// Index a folded copy of this `keyword`, so `case_insensitive`
    /// queries have something to look in.
    pub fn lowercase(mut self) -> Field {
        self.lowercase = true;
        self
    }
    /// Term positions, for a `text` field. On by default server-side;
    /// pass `false` to drop them, which also drops `phrase` support.
    pub fn positions(mut self, on: bool) -> Field {
        self.positions = Some(on);
        self
    }
    /// Index shingles and an edge-ngram copy, for search-as-you-type.
    pub fn search_as_you_type(mut self) -> Field {
        self.search_as_you_type = true;
        self
    }
    /// Vector length, for a `dense_vector` field. Required there, and a
    /// query vector of a different length is refused rather than scored.
    ///
    /// A `dense_vector` must also be [`Field::fast`] -- its values are read
    /// per candidate document while scoring, which is what a fast field is
    /// -- and must *not* set [`Field::multi`], which it already implies.
    pub fn dims(mut self, d: usize) -> Field {
        self.dims = Some(d);
        self
    }
    /// `cosine` (the default), `dot_product` or `l2`.
    pub fn similarity(mut self, s: impl Into<String>) -> Field {
        self.similarity = Some(s.into());
        self
    }
}

/// A counter the index will accept writes for.
///
/// Counters are **declared**, not created on first write: incrementing a
/// name the schema does not list is a 400 *unknown counter*. They are a
/// separate store from the document, which is why they have their own
/// endpoint and their own section of the mapping.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CounterDef {
    pub name: String,
    pub r#type: String,
    #[serde(default)]
    pub default: f64,
}

impl CounterDef {
    pub fn new(name: impl Into<String>, r#type: impl Into<String>) -> CounterDef {
        CounterDef {
            name: name.into(),
            r#type: r#type.into(),
            default: 0.0,
        }
    }
}

/// A named analyzer that a text field calls for by name.
///
/// Synonyms are the reason to reach for one:
///
/// ```no_run
/// # use wagon_client::{AnalyzerDef, Field, IndexSchema};
/// let schema = IndexSchema::new(
///     "shop",
///     "id",
///     vec![
///         Field::new("id", "keyword"),
///         Field::new("body", "text").analyzer("withsyn"),
///     ],
/// )
/// .analyzer(
///     AnalyzerDef::new("withsyn")
///         .base("english")
///         .synonyms(["laptop", "notebook", "computer"]),
/// );
/// ```
///
/// A search for `notebook` then finds a document that says `laptop`. No
/// query option can do that: the expansion happens at index time, so it
/// is a property of the mapping rather than of the search.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AnalyzerDef {
    pub name: String,
    /// What it is built from: `standard`, `english`, and so on. The server
    /// picks a default when this is absent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub base: Option<String>,
    /// Groups of interchangeable terms. Every term in a group matches
    /// every other, and groups sharing a term are merged, so the order
    /// they are written in cannot change what a query expands to.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub synonyms: Vec<Vec<String>>,
}

impl AnalyzerDef {
    pub fn new(name: impl Into<String>) -> AnalyzerDef {
        AnalyzerDef {
            name: name.into(),
            base: None,
            synonyms: Vec::new(),
        }
    }
    pub fn base(mut self, base: impl Into<String>) -> AnalyzerDef {
        self.base = Some(base.into());
        self
    }
    /// Add one group of interchangeable terms. Single words only: a term
    /// with a space in it is refused when the index is created.
    pub fn synonyms<I, S>(mut self, group: I) -> AnalyzerDef
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.synonyms
            .push(group.into_iter().map(Into::into).collect());
        self
    }
}

/// An index schema.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IndexSchema {
    pub name: String,
    /// Must name one of `fields`.
    pub id_field: String,
    pub fields: Vec<Field>,
    /// Counters this index accepts. Writing to an undeclared counter is a
    /// 400, so anything you intend to increment belongs here.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub counters: Vec<CounterDef>,
    /// Named analyzers a text field can then call for by name.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub analyzers: Vec<AnalyzerDef>,
    /// Names the field a streaming index is sliced by. A performance
    /// choice with a sharp edge -- the server's own docs say the curves do
    /// not cross -- so read `docs/streaming.md` before reaching for it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub streaming: Option<String>,
    /// Which field decides a document's shard. Defaults to the id field.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub routing_field: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shards: Option<usize>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub commit_interval_ms: Option<u64>,
    #[serde(flatten, default, skip_serializing_if = "BTreeMap::is_empty")]
    pub extra: BTreeMap<String, Value>,
}

impl IndexSchema {
    /// Declare a counter on this index.
    pub fn counter(mut self, c: CounterDef) -> IndexSchema {
        self.counters.push(c);
        self
    }

    /// Declare a named analyzer, which a text field then calls for by name.
    pub fn analyzer(mut self, a: AnalyzerDef) -> IndexSchema {
        self.analyzers.push(a);
        self
    }

    /// Slice this index by a field. Read `docs/streaming.md` first.
    pub fn streaming(mut self, field: impl Into<String>) -> IndexSchema {
        self.streaming = Some(field.into());
        self
    }

    /// Route documents to shards by this field rather than by the id.
    pub fn routing_field(mut self, field: impl Into<String>) -> IndexSchema {
        self.routing_field = Some(field.into());
        self
    }

    pub fn new(
        name: impl Into<String>,
        id_field: impl Into<String>,
        fields: Vec<Field>,
    ) -> IndexSchema {
        IndexSchema {
            name: name.into(),
            id_field: id_field.into(),
            fields,
            counters: Vec::new(),
            analyzers: Vec::new(),
            streaming: None,
            routing_field: None,
            shards: None,
            commit_interval_ms: None,
            extra: BTreeMap::new(),
        }
    }
}

/// How to sort.
///
/// Two things to know, both of which cost this client a live-server
/// failure before they were written down:
///
/// - `field` is **always required**, including for an expression sort,
///   where it is the literal `_expr` and `expr` carries the expression.
///   Omitting it is a 400 `missing field 'field'`.
/// - Direction is **`desc: bool`**, not `order: "asc" | "desc"`. An
///   `order` key is not rejected -- the server notes unread keys and drops
///   them -- so sending the Elasticsearch spelling gives you ascending
///   results and no error at all. That is the worse failure of the two.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SortKey {
    pub field: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub desc: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub expr: Option<String>,
    /// Where documents that lack the field sort.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub missing_last: bool,
}

impl SortKey {
    /// Sort by a field. It needs `fast: true` in the schema.
    pub fn field(name: impl Into<String>, descending: bool) -> SortKey {
        SortKey {
            field: name.into(),
            desc: descending,
            expr: None,
            missing_last: false,
        }
    }
    pub fn score() -> SortKey {
        SortKey {
            field: "_score".into(),
            desc: true,
            expr: None,
            missing_last: false,
        }
    }
    /// Sort by an expression. `field` is set to `_expr`, which the server
    /// requires even though `expr` carries the real instruction.
    pub fn expr(expression: impl Into<String>, descending: bool) -> SortKey {
        SortKey {
            field: "_expr".into(),
            desc: descending,
            expr: Some(expression.into()),
            missing_last: false,
        }
    }
    /// Put documents missing the field at the end.
    pub fn missing_last(mut self) -> SortKey {
        self.missing_last = true;
        self
    }
}

/// A search request.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct SearchRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub query: Option<Query>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub from: Option<usize>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub size: Option<usize>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub sort: Vec<SortKey>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub track_total_hits: Option<bool>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub aggs: BTreeMap<String, Value>,
    /// One hit per distinct value of a field.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub collapse: Option<Collapse>,
    /// Fields to return. Empty returns the whole stored source.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub source: Vec<String>,
    /// Fields to drop from the returned source. Applied after `source`, as
    /// in Elasticsearch, so a field named in both is left out.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub source_exclude: Vec<String>,
    /// Visible to ranking and filter expressions as `param("name")`.
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub params: BTreeMap<String, Value>,
    /// A second scoring pass over the top hits of the first.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rerank: Option<Rerank>,
    /// Matched snippets, which arrive in each [`Hit::highlight`].
    #[serde(skip_serializing_if = "Option::is_none")]
    pub highlight: Option<Highlight>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub timeout_ms: Option<u64>,
    /// Assertion that the query cannot match documents on other shards.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub routing: Option<String>,
    /// Point-in-time cursor, for deep iteration.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cursor: Option<String>,
    #[serde(flatten, default, skip_serializing_if = "BTreeMap::is_empty")]
    pub extra: BTreeMap<String, Value>,
}

/// One hit per distinct value of a field.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct Collapse {
    pub field: String,
    /// How many of the collapsed documents to return beside the
    /// representative one.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub inner_hits: Option<usize>,
}

impl Collapse {
    pub fn new(field: impl Into<String>) -> Collapse {
        Collapse {
            field: field.into(),
            inner_hits: None,
        }
    }
    pub fn inner_hits(mut self, n: usize) -> Collapse {
        self.inner_hits = Some(n);
        self
    }
}

/// A second scoring pass over the top `window` hits of the first.
///
/// The window is the point: the expression may be expensive -- it can read
/// counters, which the first pass does not -- so it runs over a bounded
/// prefix rather than every match. A window smaller than `size` leaves the
/// tail unranked without saying so, so keep it at least as large.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Rerank {
    pub expr: String,
    pub window: usize,
}

impl Rerank {
    pub fn new(expr: impl Into<String>, window: usize) -> Rerank {
        Rerank {
            expr: expr.into(),
            window,
        }
    }
}

/// Per-field highlighting options.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct HighlightField {
    /// Characters per snippet. The server picks a default when absent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fragment_size: Option<usize>,
}

/// Ask for matched snippets, returned per hit in [`Hit::highlight`].
///
/// Highlighting reads the field's term positions, so a `text` field
/// declared without them cannot be highlighted.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct Highlight {
    pub fields: BTreeMap<String, HighlightField>,
    /// Defaults to `<em>` server-side.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pre_tag: Option<String>,
    /// Defaults to `</em>` server-side.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub post_tag: Option<String>,
}

impl Highlight {
    /// Highlight these fields with the server's default fragment size.
    pub fn fields<I, S>(names: I) -> Highlight
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        Highlight {
            fields: names
                .into_iter()
                .map(|n| (n.into(), HighlightField::default()))
                .collect(),
            pre_tag: None,
            post_tag: None,
        }
    }
    pub fn field(mut self, name: impl Into<String>, fragment_size: usize) -> Highlight {
        self.fields.insert(
            name.into(),
            HighlightField {
                fragment_size: Some(fragment_size),
            },
        );
        self
    }
    pub fn tags(mut self, pre: impl Into<String>, post: impl Into<String>) -> Highlight {
        self.pre_tag = Some(pre.into());
        self.post_tag = Some(post.into());
        self
    }
}

impl SearchRequest {
    pub fn new(query: Query) -> SearchRequest {
        SearchRequest {
            query: Some(query),
            ..Default::default()
        }
    }
    pub fn size(mut self, n: usize) -> SearchRequest {
        self.size = Some(n);
        self
    }
    pub fn from(mut self, n: usize) -> SearchRequest {
        self.from = Some(n);
        self
    }
    pub fn sort(mut self, k: SortKey) -> SearchRequest {
        self.sort.push(k);
        self
    }
    pub fn track_total_hits(mut self, yes: bool) -> SearchRequest {
        self.track_total_hits = Some(yes);
        self
    }
    pub fn agg(mut self, name: impl Into<String>, body: Value) -> SearchRequest {
        self.aggs.insert(name.into(), body);
        self
    }
    pub fn collapse(mut self, c: Collapse) -> SearchRequest {
        self.collapse = Some(c);
        self
    }
    /// Return only these fields of the stored source.
    pub fn source<I, S>(mut self, fields: I) -> SearchRequest
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.source = fields.into_iter().map(Into::into).collect();
        self
    }
    /// Drop these fields from the returned source.
    pub fn source_exclude<I, S>(mut self, fields: I) -> SearchRequest
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.source_exclude = fields.into_iter().map(Into::into).collect();
        self
    }
    /// A value an expression can read as `param("name")`.
    pub fn param(mut self, name: impl Into<String>, v: impl Into<Value>) -> SearchRequest {
        self.params.insert(name.into(), v.into());
        self
    }
    pub fn rerank(mut self, r: Rerank) -> SearchRequest {
        self.rerank = Some(r);
        self
    }
    pub fn highlight(mut self, h: Highlight) -> SearchRequest {
        self.highlight = Some(h);
        self
    }
    pub fn timeout_ms(mut self, ms: u64) -> SearchRequest {
        self.timeout_ms = Some(ms);
        self
    }
    pub fn routing(mut self, r: impl Into<String>) -> SearchRequest {
        self.routing = Some(r.into());
        self
    }
    pub fn cursor(mut self, c: impl Into<String>) -> SearchRequest {
        self.cursor = Some(c.into());
        self
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct Hit {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub score: f64,
    /// The stored document. The server calls this `source`; a client that
    /// reads `doc` gets `None` on every hit and no error anywhere.
    #[serde(default)]
    pub source: Option<Value>,
    /// The values this hit sorted on, when the request sorted.
    #[serde(default)]
    pub sort_values: Vec<Value>,
    /// Matched snippets per field, when the request asked for them.
    #[serde(default)]
    pub highlight: BTreeMap<String, Vec<String>>,
    /// The documents behind a collapsed hit, when `inner_hits` asked.
    #[serde(default)]
    pub inner_hits: Vec<Hit>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SearchResponse {
    #[serde(default)]
    pub hits: Vec<Hit>,
    #[serde(default)]
    pub total: u64,
    #[serde(default)]
    pub took_ms: f64,
    /// True when the deadline cut the search short.
    ///
    /// The hits are then a partial answer to the question asked, and
    /// `total` counts only what was reached. Nothing else in the response
    /// distinguishes that from a complete one, so a caller that sets
    /// [`SearchRequest::timeout_ms`] and does not read this is reporting
    /// partial results as final.
    #[serde(default)]
    pub timed_out: bool,
    /// The cursor to pass to the next page, when the search opened one.
    #[serde(default)]
    pub cursor: Option<String>,
    #[serde(default)]
    pub aggs: BTreeMap<String, Value>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct WriteResponse {
    #[serde(default)]
    pub id: String,
    /// `created` or `updated`. For a counters write this describes the
    /// **counter record**, not the document: the first counters call on a
    /// document that already exists still reports `created`, because the
    /// document had no counters until it made some.
    #[serde(default)]
    pub result: String,
    #[serde(default)]
    pub version: u64,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct BulkItem {
    /// Position in the batch you sent.
    #[serde(default)]
    pub item: usize,
    #[serde(default)]
    pub op: String,
    #[serde(default)]
    pub id: String,
    /// Per-line HTTP status. This, not an `error` key, is how a bulk
    /// response reports that one line failed while the request as a whole
    /// returned 200.
    #[serde(default)]
    pub status: u16,
    #[serde(default)]
    pub error: Option<Value>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl BulkItem {
    /// Whether this line failed.
    pub fn failed(&self) -> bool {
        self.error.is_some() || (self.status != 0 && !(200..300).contains(&self.status))
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct BulkResponse {
    #[serde(default)]
    pub errors: bool,
    #[serde(default)]
    pub items: Vec<BulkItem>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl BulkResponse {
    /// The items that failed. A bulk request answers 200 with
    /// `errors: true` when individual lines failed, so checking the
    /// request's status alone silently loses writes.
    pub fn failures(&self) -> Vec<&BulkItem> {
        self.items.iter().filter(|i| i.failed()).collect()
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct GetDocResponse {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub found: bool,
    /// The stored document, under the name the server uses.
    #[serde(default)]
    pub source: Option<Value>,
    #[serde(default)]
    pub version: u64,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct MgetResponse {
    #[serde(default)]
    pub docs: Vec<GetDocResponse>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct IndexInfo {
    /// The server does not repeat the name at the top level of
    /// `GET /v1/indices/{index}`; it is inside `schema`. Use
    /// [`IndexInfo::name`], which looks in both places.
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub stats: Option<Value>,
    #[serde(default)]
    pub schema: Option<Value>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl IndexInfo {
    /// The index's name, from wherever the server put it.
    pub fn name(&self) -> &str {
        if !self.name.is_empty() {
            return &self.name;
        }
        self.schema
            .as_ref()
            .and_then(|s| s.get("name"))
            .and_then(Value::as_str)
            .unwrap_or("")
    }

    /// One field of `stats`, as an integer. `None` when the server did not
    /// report it.
    pub fn stat(&self, key: &str) -> Option<i64> {
        self.stats.as_ref()?.get(key)?.as_i64()
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct Acknowledged {
    #[serde(default)]
    pub acknowledged: bool,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct CountResponse {
    #[serde(default)]
    pub count: u64,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct AnalyzeResponse {
    #[serde(default)]
    pub tokens: Vec<Value>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ExplainResponse {
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NamedQuery {
    #[serde(flatten)]
    pub body: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct RoleResponse {
    #[serde(default)]
    pub role: String,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct LoggingResponse {
    #[serde(default)]
    pub level: String,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}
