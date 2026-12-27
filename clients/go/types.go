package wagon

// Query is a query body. It is left open rather than modelled as a type per
// clause: the DSL is large, the server validates it and names the offending
// key in the error, and a half-modelled union would reject queries the server
// accepts. Build it as a map, or marshal your own struct into it.
type Query = map[string]any

// FieldDef is one field in a schema.
type FieldDef struct {
	Name string `json:"name"`
	// Type is one of: text, keyword, i64, u64, f64, bool, date, json,
	// dense_vector.
	Type     string `json:"type"`
	Analyzer string `json:"analyzer,omitempty"`
	// SearchAsYouType builds prefix terms for the field.
	SearchAsYouType bool `json:"search_as_you_type,omitempty"`
	// Positions decides whether the field keeps term positions, which
	// `phrase`, `phrase_prefix` and highlighting all need. Defaults to true
	// server-side; nil leaves that alone, Ptr(false) drops them.
	//
	// A pointer for the same reason as Stored: as a bool with omitempty
	// the default-true value could not be turned off.
	Positions *bool `json:"positions,omitempty"`
	// Lowercase indexes a folded copy of a keyword, which is what every
	// case_insensitive query looks in. Defaults to false, so a plain bool
	// is enough here.
	Lowercase bool `json:"lowercase,omitempty"`
	// Stored decides whether the field comes back in a hit's source. The
	// server defaults it to true; nil leaves that alone.
	//
	// A pointer, not a bool, because the server's default is true and false
	// is the only value worth sending. As a plain bool with omitempty this
	// was unsendable in either direction -- true was omitted and defaulted
	// to true, false was omitted and also defaulted to true -- so a Go
	// caller could not turn it off, and nothing said so.
	//
	// Use Ptr(false). Before 1.7.0 an unstored field did not survive
	// _update, because the update rebuilt the document from what the index
	// stores; from 1.7.0 it reads the document store and the field survives.
	Stored *bool `json:"stored,omitempty"`
	// Indexed decides whether the field is searchable. Defaults to true
	// server-side; nil leaves that alone. Ptr(false) with Fast gives a
	// column you can sort, aggregate and rank on without paying to put it
	// in the inverted index. Same pointer, same reason, as Stored.
	Indexed *bool `json:"indexed,omitempty"`
	// Fast puts the field in a columnar copy. Sorting, aggregating and
	// expression ranking all need it, and it defaults to false: see
	// docs/queries.md, "Fast fields, and the error you will hit first".
	Fast  bool `json:"fast,omitempty"`
	Multi bool `json:"multi,omitempty"`
	// Dims is the vector length, for a dense_vector field. Required there,
	// and a query vector of a different length is refused rather than
	// scored. A dense_vector must also be Fast -- its values are read per
	// candidate document while scoring -- and must not set Multi, which it
	// already implies.
	Dims int `json:"dims,omitempty"`
	// Similarity is "cosine" (the default), "dot_product" or "l2".
	Similarity string `json:"similarity,omitempty"`
}

// CounterDef is one counter: a column mutated in place, costing no read, no
// merge, no reindex and no commit, read live during scoring.
type CounterDef struct {
	Name string `json:"name"`
	// Type is one of: i64, f64, i64_set.
	Type    string   `json:"type"`
	Default *float64 `json:"default,omitempty"`
}

// IndexSchema describes an index.
type IndexSchema struct {
	Name      string        `json:"name,omitempty"`
	IDField   string        `json:"id_field,omitempty"`
	Fields    []FieldDef    `json:"fields,omitempty"`
	Counters  []CounterDef  `json:"counters,omitempty"`
	Analyzers []AnalyzerDef `json:"analyzers,omitempty"`
	// Streaming names the field a streaming index is sliced by. A
	// performance choice with a sharp edge -- the server's own docs say the
	// curves do not cross -- so read docs/streaming.md before using it.
	Streaming        string `json:"streaming,omitempty"`
	CommitIntervalMs int    `json:"commit_interval_ms,omitempty"`
	Shards           int    `json:"shards,omitempty"`
	RoutingField     string `json:"routing_field,omitempty"`
	ShardNodes       []any  `json:"shard_nodes,omitempty"`
}

// IndexStats is what the server reports about an index's contents.
type IndexStats struct {
	NumDocs            int64 `json:"num_docs"`
	NumDocStoreRecords int64 `json:"num_doc_store_records"`
	NumCounterRecords  int64 `json:"num_counter_records"`
	LastOffset         int64 `json:"last_offset"`
	CommittedOffset    int64 `json:"committed_offset"`
}

// IndexInfo is a schema and its stats.
type IndexInfo struct {
	Schema IndexSchema `json:"schema"`
	Stats  IndexStats  `json:"stats"`
}

// Acknowledged is the answer to a schema-level write.
type Acknowledged struct {
	Acknowledged bool   `json:"acknowledged"`
	Index        string `json:"index"`
	Created      bool   `json:"created"`
}

// SortKey is one level of an explicit sort.
//
// Field is always sent: the server requires it, and an expression sort is
// the field "_expr" with Expr set rather than an absent field. Build these
// with SortByField, SortByExpr and SortByScore so the pairing cannot be
// wrong.
type SortKey struct {
	Field string `json:"field"`
	Desc  bool   `json:"desc,omitempty"`
	// Expr is the expression source, and is read only when Field is "_expr".
	Expr        string `json:"expr,omitempty"`
	MissingLast bool   `json:"missing_last,omitempty"`
}

// SortByField sorts by a field. The field needs fast: true in the schema.
func SortByField(field string, desc bool) SortKey {
	return SortKey{Field: field, Desc: desc}
}

// SortByScore sorts by relevance, which is also the default with no sort.
func SortByScore(desc bool) SortKey {
	return SortKey{Field: "_score", Desc: desc}
}

// SortByExpr sorts by a compiled expression over fast fields, live counters,
// per-request parameters and now().
//
//	wagon.SortByExpr(`counter("likes")`, true)
func SortByExpr(expr string, desc bool) SortKey {
	return SortKey{Field: "_expr", Expr: expr, Desc: desc}
}

// Collapse keeps one hit per value of a field. InnerHits additionally
// returns the next best few within each group.
type Collapse struct {
	Field     string `json:"field"`
	InnerHits *int   `json:"inner_hits,omitempty"`
}

// Rerank is a second scoring pass over the top `Window` hits of the first.
//
// The point of the window: the expression may be expensive -- it can read
// counters, which the first pass does not -- so it runs over a bounded
// prefix rather than every match. A window smaller than Size silently
// leaves the tail unranked, so keep it at least as large.
type Rerank struct {
	Expr   string `json:"expr"`
	Window int    `json:"window"`
}

// HighlightField is the per-field highlighting options.
type HighlightField struct {
	FragmentSize *int `json:"fragment_size,omitempty"`
}

// Highlight asks for matched snippets, returned per hit in Hit.Highlight.
//
// PreTag and PostTag default to "<em>" and "</em>" server-side; leave them
// empty to take those. Highlighting needs the field's term positions, so a
// text field declared with "positions": false cannot be highlighted.
type Highlight struct {
	Fields  map[string]HighlightField `json:"fields"`
	PreTag  string                    `json:"pre_tag,omitempty"`
	PostTag string                    `json:"post_tag,omitempty"`
}

// AnalyzerDef is a named analyzer that a text field calls for by name.
//
// Synonyms are the reason to reach for one. With
//
//	Analyzers: []AnalyzerDef{{
//	    Name: "withsyn", Base: "english",
//	    Synonyms: [][]string{{"laptop", "notebook", "computer"}},
//	}},
//	Fields: []FieldDef{{Name: "body", Type: "text", Analyzer: "withsyn"}},
//
// a search for "notebook" finds a document that says "laptop". No query
// option can do that: the expansion happens when the document is indexed.
type AnalyzerDef struct {
	Name string `json:"name"`
	// The analyzer it is built from: "standard", "english", and so on.
	// Empty takes the server's default.
	Base string `json:"base,omitempty"`
	// Groups of interchangeable terms. Every term in a group matches every
	// other, and groups sharing a term are merged, so the order they are
	// written in cannot change what a query expands to. Single words only:
	// a term with a space is refused when the index is created.
	Synonyms [][]string `json:"synonyms,omitempty"`
}

// SearchRequest is a search body.
//
// From is a *int rather than an int because 0 is a meaningful value that
// must not be omitted when it was asked for, and is wrong to send when it
// was not. Size is the same.
type SearchRequest struct {
	Query    Query          `json:"query,omitempty"`
	From     *int           `json:"from,omitempty"`
	Size     *int           `json:"size,omitempty"`
	Sort     []SortKey      `json:"sort,omitempty"`
	Collapse *Collapse      `json:"collapse,omitempty"`
	Aggs     map[string]any `json:"aggs,omitempty"`
	Source   []string       `json:"source,omitempty"`
	// SourceExclude drops fields from the returned source. Applied after
	// Source, as in Elasticsearch, so a field named in both is left out.
	SourceExclude []string       `json:"source_exclude,omitempty"`
	Params        map[string]any `json:"params,omitempty"`
	// Rerank is a second scoring pass over the top hits of the first.
	Rerank *Rerank `json:"rerank,omitempty"`
	// Highlight asks for matched snippets, which arrive in Hit.Highlight.
	Highlight      *Highlight `json:"highlight,omitempty"`
	TimeoutMs      int        `json:"timeout_ms,omitempty"`
	TrackTotalHits *bool      `json:"track_total_hits,omitempty"`
	Routing        string     `json:"routing,omitempty"`
	Cursor         string     `json:"cursor,omitempty"`

	// Index is set by the client from the method argument; setting it here
	// is ignored.
	Index string `json:"index,omitempty"`
}

// Hit is one search result.
type Hit struct {
	ID         string         `json:"id"`
	Score      float64        `json:"score"`
	Source     map[string]any `json:"source,omitempty"`
	SortValues []any          `json:"sort_values,omitempty"`
	InnerHits  []Hit          `json:"inner_hits,omitempty"`
	// Highlight holds the matched snippets, per field, when the request
	// asked for them. Empty otherwise.
	Highlight map[string][]string `json:"highlight,omitempty"`
}

// SearchResponse is what a search returns.
type SearchResponse struct {
	TookMs int64 `json:"took_ms"`
	Total  int64 `json:"total"`
	// TimedOut is true when the deadline cut the search short. The hits
	// are then a partial answer and Total counts only what was reached;
	// nothing else in the response tells them apart from a complete one.
	TimedOut bool           `json:"timed_out"`
	Hits     []Hit          `json:"hits"`
	Aggs     map[string]any `json:"aggs,omitempty"`
	// Cursor continues a deep page. Empty when there is no next page.
	Cursor string `json:"cursor,omitempty"`
}

// CountResponse is what a count returns.
type CountResponse struct {
	Index string `json:"index"`
	Count int64  `json:"count"`
}

// WriteResponse is the answer to a single-document write.
type WriteResponse struct {
	Index string `json:"index"`
	ID    string `json:"id"`
	// Result is created, updated or deleted.
	Result string `json:"result"`
	// Offset is the position in the write log: what was made durable.
	Offset  int64 `json:"offset"`
	Version int64 `json:"version"`
}

// BulkItem is one operation's outcome inside a bulk response.
type BulkItem struct {
	Item    int               `json:"item"`
	Op      string            `json:"op"`
	Status  int               `json:"status"`
	ID      string            `json:"id,omitempty"`
	Offset  int64             `json:"offset,omitempty"`
	Version int64             `json:"version,omitempty"`
	Error   map[string]string `json:"error,omitempty"`
}

// BulkResponse is the answer to a bulk request.
//
// Errors being true does not mean nothing applied: the operations that
// succeeded did. Walk Items.
type BulkResponse struct {
	TookMs int64      `json:"took_ms"`
	Errors bool       `json:"errors"`
	Items  []BulkItem `json:"items"`
}

// GetDocResponse is a document-store read.
type GetDocResponse struct {
	Index   string `json:"index"`
	ID      string `json:"id"`
	Found   bool   `json:"found"`
	Version int64  `json:"version"`
	Source  any    `json:"source"`
}

// MgetItem is one document in an mget response.
type MgetItem struct {
	ID      string `json:"id"`
	Found   bool   `json:"found"`
	Version int64  `json:"version"`
	Source  any    `json:"source,omitempty"`
}

// MgetResponse is the answer to an mget.
type MgetResponse struct {
	Docs []MgetItem `json:"docs"`
}

// AnalyzeToken is one token from the analyzer.
type AnalyzeToken struct {
	Token       string `json:"token"`
	StartOffset int    `json:"start_offset"`
	EndOffset   int    `json:"end_offset"`
	Position    int    `json:"position"`
}

// AnalyzeResponse is what _analyze returns.
type AnalyzeResponse struct {
	Analyzer string         `json:"analyzer"`
	Tokens   []AnalyzeToken `json:"tokens"`
}

// ExplainResponse is what _explain returns.
type ExplainResponse struct {
	ID          string  `json:"id"`
	Matched     bool    `json:"matched"`
	Score       float64 `json:"score"`
	Explanation any     `json:"explanation"`
}

// Refresh says when a write should become visible.
type Refresh string

const (
	// RefreshNone returns as soon as the write is durable. The default.
	RefreshNone Refresh = ""
	// RefreshTrue commits before returning.
	RefreshTrue Refresh = "true"
	// RefreshFalse is the explicit form of the default.
	RefreshFalse Refresh = "false"
	// RefreshWaitFor waits for the next scheduled commit rather than
	// forcing one.
	RefreshWaitFor Refresh = "wait_for"
)

// CounterOp is one in-place counter mutation: the hot path, applied with no
// read, no merge, no reindex and no commit, and read live during scoring.
//
// Build them with the helpers below. The server reads a "kind" tag and the
// payload key differs by kind -- set takes value, incr takes by, the set
// operations take values -- so a hand-built map is easy to get wrong in a
// way that is a 400 rather than a type error.
type CounterOp map[string]any

// Incr adds to a counter. The common case: a like, a view.
func Incr(name string, by float64) CounterOp {
	return CounterOp{"kind": "incr", "name": name, "by": by}
}

// Set sets a counter to a value.
func Set(name string, value float64) CounterOp {
	return CounterOp{"kind": "set", "name": name, "value": value}
}

// Ptr returns a pointer to v. It is here for the optional fields of
// SearchRequest, where 0 and false are meaningful values.
func Ptr[T any](v T) *T { return &v }

// UpdateOp is one field-level update operation. Build them with the helpers
// below: the server reads a "kind" tag, and a wrong one is a 400 rather than
// a silent no-op.
type UpdateOp map[string]any

// SetField sets a field.
func SetField(field string, value any) UpdateOp {
	return UpdateOp{"kind": "set", "field": field, "value": value}
}

// SetFieldIfAbsent sets a field only when it is currently absent or null.
func SetFieldIfAbsent(field string, value any) UpdateOp {
	return UpdateOp{"kind": "set_if_absent", "field": field, "value": value}
}

// UnsetField removes a field.
func UnsetField(field string) UpdateOp {
	return UpdateOp{"kind": "unset", "field": field}
}

// IncrField adds to a numeric field. This is a field, not a counter: a
// counter is the in-place column that costs no reindex, and Incr is its
// helper.
func IncrField(field string, by float64) UpdateOp {
	return UpdateOp{"kind": "incr", "field": field, "by": by}
}

// AppendUnique appends to a multi-valued field, skipping values already
// present.
func AppendUnique(field string, values []any) UpdateOp {
	return UpdateOp{"kind": "append_unique", "field": field, "values": values}
}

// RemoveValues removes values from a multi-valued field.
func RemoveValues(field string, values []any) UpdateOp {
	return UpdateOp{"kind": "remove_values", "field": field, "values": values}
}

// Trim keeps at most max values, dropping the oldest first.
func Trim(field string, max int) UpdateOp {
	return UpdateOp{"kind": "trim", "field": field, "max": max}
}

// AddToSet adds to an i64_set counter.
func AddToSet(name string, values []int64) CounterOp {
	return CounterOp{"kind": "add_to_set", "name": name, "values": values}
}

// RemoveFromSet removes from an i64_set counter.
func RemoveFromSet(name string, values []int64) CounterOp {
	return CounterOp{"kind": "remove_from_set", "name": name, "values": values}
}

// TrimSet bounds a set counter's size, dropping its oldest entries. max is
// a count, not a value. Without it a set counter grows without limit, and
// it grows in the column that is read on every scoring pass.
func TrimSet(name string, max int) CounterOp {
	return CounterOp{"kind": "trim_set", "name": name, "max": max}
}
