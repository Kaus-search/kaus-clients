//! A Rust client for [wagond](https://github.com/wagondb/wagondb).
//!
//! ```no_run
//! use wagon_client::{Client, Field, IndexSchema, Query, SearchRequest};
//!
//! # async fn example() -> wagon_client::Result<()> {
//! let client = Client::builder("http://localhost:9200").build()?;
//!
//! client
//!     .create_index(
//!         "books",
//!         IndexSchema::new(
//!             "books",
//!             "id",
//!             vec![
//!                 Field::new("id", "keyword"),
//!                 Field::new("title", "text"),
//!                 Field::new("year", "i64").fast(),
//!             ],
//!         ),
//!     )
//!     .await?;
//!
//! client.index("books", serde_json::json!({"id": "1", "title": "The Hobbit", "year": 1937})).await?;
//! client.refresh("books").await?;
//!
//! let found = client
//!     .search("books", SearchRequest::new(Query::match_("title", "hobbit")).size(10))
//!     .await?;
//! println!("{} hits", found.total);
//! # Ok(())
//! # }
//! ```
//!
//! # Wagon is not Elasticsearch on the wire
//!
//! Three differences account for most of the trouble when porting, and
//! this client's types make each of them unrepresentable rather than
//! merely documented:
//!
//! - A query is a **tagged union** -- `{"type":"match",...}`, not
//!   `{"match":{...}}`. See [`Query`].
//! - A bulk body is **one tagged object per line** -- `{"op":"index",...}`
//!   -- not an action/source pair. See [`BulkOp`].
//! - An update takes a **list of operations**, not a replacement document.
//!   See [`UpdateOp`].

#![forbid(unsafe_code)]
#![warn(missing_debug_implementations)]

mod error;
mod ops;
mod query;
mod types;

pub use error::{ApiError, Error, Result};
pub use ops::{BulkOp, CounterOp, UpdateOp};
pub use query::{Bool, FieldBoost, Fuzziness, Query, ScoreMode};
pub use types::*;

use serde::de::DeserializeOwned;
use serde::Serialize;
use serde_json::Value;
use std::collections::BTreeMap;
use std::time::Duration;

/// Default idle connections kept per host.
///
/// reqwest's own default is effectively unbounded per host but the pool is
/// idle-timed; pinning it makes the behaviour the same whatever version is
/// in the tree, which matters for a client whose load pattern is many
/// small requests to one host.
const DEFAULT_POOL_IDLE_PER_HOST: usize = 32;

/// Builds a [`Client`].
#[derive(Debug, Clone)]
pub struct ClientBuilder {
    base: String,
    token: Option<String>,
    basic: Option<(String, String)>,
    timeout: Duration,
    retries: u32,
    pool_idle_per_host: usize,
    user_agent: String,
}

impl ClientBuilder {
    /// Bearer-token authentication.
    pub fn token(mut self, t: impl Into<String>) -> ClientBuilder {
        self.token = Some(t.into());
        self
    }
    /// HTTP basic authentication.
    pub fn basic_auth(mut self, user: impl Into<String>, pass: impl Into<String>) -> ClientBuilder {
        self.basic = Some((user.into(), pass.into()));
        self
    }
    /// Per-request timeout. Applies to each attempt, not to the whole
    /// retry sequence.
    pub fn timeout(mut self, d: Duration) -> ClientBuilder {
        self.timeout = d;
        self
    }
    /// How many times to retry a retryable failure. 0 disables retries.
    pub fn retries(mut self, n: u32) -> ClientBuilder {
        self.retries = n;
        self
    }
    pub fn pool_idle_per_host(mut self, n: usize) -> ClientBuilder {
        self.pool_idle_per_host = n;
        self
    }
    pub fn user_agent(mut self, ua: impl Into<String>) -> ClientBuilder {
        self.user_agent = ua.into();
        self
    }

    pub fn build(self) -> Result<Client> {
        let http = reqwest::Client::builder()
            .timeout(self.timeout)
            .pool_max_idle_per_host(self.pool_idle_per_host)
            .user_agent(self.user_agent)
            .build()?;
        Ok(Client {
            http,
            base: self.base.trim_end_matches('/').to_string(),
            token: self.token,
            basic: self.basic,
            retries: self.retries,
        })
    }
}

/// A client for one wagond endpoint.
///
/// Cheap to clone: clones share one connection pool, which is what you
/// want. Build one and keep it.
#[derive(Debug, Clone)]
pub struct Client {
    http: reqwest::Client,
    base: String,
    token: Option<String>,
    basic: Option<(String, String)>,
    retries: u32,
}

/// Options on a write.
#[derive(Debug, Clone, Default)]
pub struct WriteOptions {
    /// Make the write visible to search before returning. Convenient in
    /// tests and expensive in production: it forces a commit.
    pub refresh: bool,
    /// Fail unless the document is at this version.
    pub if_version: Option<u64>,
}

impl WriteOptions {
    pub fn refresh() -> WriteOptions {
        WriteOptions {
            refresh: true,
            if_version: None,
        }
    }
    pub fn if_version(v: u64) -> WriteOptions {
        WriteOptions {
            refresh: false,
            if_version: Some(v),
        }
    }
    fn query(&self) -> Vec<(&'static str, String)> {
        let mut q = Vec::new();
        if self.refresh {
            q.push(("refresh", "true".to_string()));
        }
        if let Some(v) = self.if_version {
            q.push(("if_version", v.to_string()));
        }
        q
    }
}

impl Client {
    /// A builder for a client pointed at `base`, e.g. `http://localhost:9200`.
    pub fn builder(base: impl Into<String>) -> ClientBuilder {
        ClientBuilder {
            base: base.into(),
            token: None,
            basic: None,
            timeout: Duration::from_secs(30),
            retries: 2,
            pool_idle_per_host: DEFAULT_POOL_IDLE_PER_HOST,
            user_agent: concat!("wagon-client-rust/", env!("CARGO_PKG_VERSION")).to_string(),
        }
    }

    /// A client with the defaults.
    pub fn new(base: impl Into<String>) -> Result<Client> {
        Client::builder(base).build()
    }

    fn url(&self, path: &str) -> String {
        format!("{}{}", self.base, path)
    }

    /// Percent-encode one path segment.
    ///
    /// A document id may contain a slash or a space, and pasting it into a
    /// path unencoded either routes to the wrong place or fails to parse.
    /// `a/b` must go on the wire as `a%2Fb`.
    fn seg(s: &str) -> String {
        let mut out = String::with_capacity(s.len());
        for b in s.as_bytes() {
            match b {
                b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                    out.push(*b as char)
                }
                _ => out.push_str(&format!("%{b:02X}")),
            }
        }
        out
    }

    async fn send(
        &self,
        method: reqwest::Method,
        path: &str,
        query: &[(&str, String)],
        body: Option<Body>,
    ) -> Result<Vec<u8>> {
        let attempts = self.retries + 1;
        let mut last: Option<Error> = None;
        for attempt in 0..attempts {
            if attempt > 0 {
                // Exponential backoff. A plain sleep, deliberately: a timer
                // that does not hold the runtime open is how a program that
                // retries exits silently mid-retry.
                let ms = 100u64 << (attempt - 1).min(5);
                tokio::time::sleep(Duration::from_millis(ms)).await;
            }
            let mut req = self.http.request(method.clone(), self.url(path));
            if !query.is_empty() {
                req = req.query(query);
            }
            if let Some(t) = &self.token {
                req = req.bearer_auth(t);
            }
            if let Some((u, p)) = &self.basic {
                req = req.basic_auth(u, Some(p));
            }
            req = match &body {
                Some(Body::Json(v)) => req
                    .header("content-type", "application/json")
                    .body(v.clone()),
                Some(Body::Ndjson(s)) => req
                    .header("content-type", "application/x-ndjson")
                    .body(s.clone()),
                None => req,
            };

            let resp = match req.send().await {
                Ok(r) => r,
                Err(e) => {
                    let err = Error::Connection(e);
                    if attempt + 1 < attempts && err.is_retryable() {
                        last = Some(err);
                        continue;
                    }
                    return Err(err);
                }
            };

            let status = resp.status().as_u16();
            let retry_after = resp
                .headers()
                .get("retry-after")
                .and_then(|v| v.to_str().ok())
                .and_then(|v| v.parse::<u64>().ok());
            let bytes = resp.bytes().await.map_err(Error::Connection)?.to_vec();

            if (200..300).contains(&status) {
                return Ok(bytes);
            }
            let err = Error::from_response(
                status,
                String::from_utf8_lossy(&bytes).into_owned(),
                retry_after,
            );
            if attempt + 1 < attempts && err.is_retryable() {
                last = Some(err);
                continue;
            }
            return Err(err);
        }
        Err(last.unwrap_or_else(|| Error::Url("no attempts were made".into())))
    }

    async fn json<T: DeserializeOwned>(
        &self,
        method: reqwest::Method,
        path: &str,
        query: &[(&str, String)],
        body: Option<Body>,
    ) -> Result<T> {
        let bytes = self.send(method, path, query, body).await?;
        if bytes.is_empty() {
            // A 204 and friends. Let serde decide whether the caller's type
            // can be built from nothing (`()` can).
            return Ok(serde_json::from_str("null")?);
        }
        Ok(serde_json::from_slice(&bytes)?)
    }

    async fn nothing(
        &self,
        method: reqwest::Method,
        path: &str,
        query: &[(&str, String)],
        body: Option<Body>,
    ) -> Result<()> {
        self.send(method, path, query, body).await?;
        Ok(())
    }

    fn body(v: &impl Serialize) -> Result<Body> {
        Ok(Body::Json(serde_json::to_vec(v)?))
    }

    // ---- documents -------------------------------------------------

    /// Index one document. The id comes from the schema's `id_field`.
    pub async fn index(&self, index: &str, doc: impl Serialize) -> Result<WriteResponse> {
        self.index_with(index, doc, &WriteOptions::default()).await
    }

    pub async fn index_with(
        &self,
        index: &str,
        doc: impl Serialize,
        opts: &WriteOptions,
    ) -> Result<WriteResponse> {
        let path = format!("/v1/indices/{}/_doc", Self::seg(index));
        self.json(
            reqwest::Method::POST,
            &path,
            &opts.query(),
            Some(Self::body(&doc)?),
        )
        .await
    }

    /// Apply a list of operations to a document.
    ///
    /// Note this takes `ops`, not a document: Wagon updates are operational.
    pub async fn update(
        &self,
        index: &str,
        id: &str,
        ops: Vec<UpdateOp>,
        upsert: Option<Value>,
    ) -> Result<WriteResponse> {
        self.update_with(index, id, ops, upsert, &WriteOptions::default())
            .await
    }

    pub async fn update_with(
        &self,
        index: &str,
        id: &str,
        ops: Vec<UpdateOp>,
        upsert: Option<Value>,
        opts: &WriteOptions,
    ) -> Result<WriteResponse> {
        // The id travels in the body, not the path. `/_update/{id}` is a
        // 405: the route is `/_update` and it reads `id` from the JSON.
        #[derive(Serialize)]
        struct Req<'a> {
            id: &'a str,
            ops: Vec<UpdateOp>,
            #[serde(skip_serializing_if = "Option::is_none")]
            upsert: Option<Value>,
        }
        let path = format!("/v1/indices/{}/_update", Self::seg(index));
        self.json(
            reqwest::Method::POST,
            &path,
            &opts.query(),
            Some(Self::body(&Req { id, ops, upsert })?),
        )
        .await
    }

    /// Apply counter operations to a document.
    ///
    /// The `result` in the response describes the **counter record**, not
    /// the document: the first call on an existing document reports
    /// `created`, because it had no counters until this made some.
    pub async fn counters(
        &self,
        index: &str,
        id: &str,
        ops: Vec<CounterOp>,
    ) -> Result<WriteResponse> {
        self.counters_with(index, id, ops, &WriteOptions::default())
            .await
    }

    pub async fn counters_with(
        &self,
        index: &str,
        id: &str,
        ops: Vec<CounterOp>,
        opts: &WriteOptions,
    ) -> Result<WriteResponse> {
        // As with update, the id is in the body. `POST /_counters/{id}`
        // answers 405, because that path exists only for `GET`.
        #[derive(Serialize)]
        struct Req<'a> {
            id: &'a str,
            ops: Vec<CounterOp>,
        }
        let path = format!("/v1/indices/{}/_counters", Self::seg(index));
        self.json(
            reqwest::Method::POST,
            &path,
            &opts.query(),
            Some(Self::body(&Req { id, ops })?),
        )
        .await
    }

    /// Read a document's counters back without running a query.
    pub async fn get_counters(&self, index: &str, id: &str) -> Result<Value> {
        let path = format!(
            "/v1/indices/{}/_counters/{}",
            Self::seg(index),
            Self::seg(id)
        );
        self.json(reqwest::Method::GET, &path, &[], None).await
    }

    pub async fn delete(&self, index: &str, id: &str) -> Result<WriteResponse> {
        self.delete_with(index, id, &WriteOptions::default()).await
    }

    pub async fn delete_with(
        &self,
        index: &str,
        id: &str,
        opts: &WriteOptions,
    ) -> Result<WriteResponse> {
        let path = format!("/v1/indices/{}/_doc/{}", Self::seg(index), Self::seg(id));
        self.json(reqwest::Method::DELETE, &path, &opts.query(), None)
            .await
    }

    /// Many writes in one request.
    ///
    /// Check [`BulkResponse::failures`]: a bulk request answers 200 with
    /// `errors: true` when individual lines failed, so a status check alone
    /// loses writes silently.
    pub async fn bulk(&self, index: &str, ops: Vec<BulkOp>) -> Result<BulkResponse> {
        self.bulk_with(index, ops, &WriteOptions::default()).await
    }

    pub async fn bulk_with(
        &self,
        index: &str,
        ops: Vec<BulkOp>,
        opts: &WriteOptions,
    ) -> Result<BulkResponse> {
        let mut body = String::new();
        for op in &ops {
            body.push_str(&serde_json::to_string(op)?);
            body.push('\n');
        }
        let path = format!("/v1/indices/{}/_bulk", Self::seg(index));
        self.json(
            reqwest::Method::POST,
            &path,
            &opts.query(),
            Some(Body::Ndjson(body.into_bytes())),
        )
        .await
    }

    pub async fn get(&self, index: &str, id: &str) -> Result<GetDocResponse> {
        let path = format!("/v1/indices/{}/_doc/{}", Self::seg(index), Self::seg(id));
        self.json(reqwest::Method::GET, &path, &[], None).await
    }

    pub async fn mget(&self, index: &str, ids: &[String]) -> Result<MgetResponse> {
        #[derive(Serialize)]
        struct Req<'a> {
            ids: &'a [String],
        }
        let path = format!("/v1/indices/{}/_mget", Self::seg(index));
        self.json(
            reqwest::Method::POST,
            &path,
            &[],
            Some(Self::body(&Req { ids })?),
        )
        .await
    }

    // ---- indices ---------------------------------------------------

    /// The name of every index on the node.
    ///
    /// Names, not objects: the route answers `{"indices": ["books", ...]}`.
    /// This returned `Vec<IndexInfo>` until a Java client was written
    /// against the same route and found that nothing here ever called it;
    /// a list of structs cannot deserialize a list of strings, so it had
    /// never worked. Call [`Client::get_index`] for a schema and its stats.
    pub async fn list_indices(&self) -> Result<Vec<String>> {
        #[derive(serde::Deserialize)]
        struct Res {
            #[serde(default)]
            indices: Vec<String>,
        }
        let res: Res = self
            .json(reqwest::Method::GET, "/v1/indices", &[], None)
            .await?;
        Ok(res.indices)
    }

    pub async fn create_index(&self, index: &str, schema: IndexSchema) -> Result<Acknowledged> {
        let path = format!("/v1/indices/{}", Self::seg(index));
        self.json(reqwest::Method::PUT, &path, &[], Some(Self::body(&schema)?))
            .await
    }

    pub async fn get_index(&self, index: &str) -> Result<IndexInfo> {
        let path = format!("/v1/indices/{}", Self::seg(index));
        self.json(reqwest::Method::GET, &path, &[], None).await
    }

    pub async fn delete_index(&self, index: &str) -> Result<Acknowledged> {
        let path = format!("/v1/indices/{}", Self::seg(index));
        self.json(reqwest::Method::DELETE, &path, &[], None).await
    }

    pub async fn put_schema(&self, index: &str, schema: IndexSchema) -> Result<Acknowledged> {
        let path = format!("/v1/indices/{}/_schema", Self::seg(index));
        self.json(reqwest::Method::PUT, &path, &[], Some(Self::body(&schema)?))
            .await
    }

    /// Commit, making recent writes visible to search.
    pub async fn refresh(&self, index: &str) -> Result<()> {
        let path = format!("/v1/indices/{}/_refresh", Self::seg(index));
        self.nothing(reqwest::Method::POST, &path, &[], None).await
    }

    // ---- search ----------------------------------------------------

    pub async fn search(&self, index: &str, req: SearchRequest) -> Result<SearchResponse> {
        let path = format!("/v1/indices/{}/_search", Self::seg(index));
        self.json(reqwest::Method::POST, &path, &[], Some(Self::body(&req)?))
            .await
    }

    pub async fn count(&self, index: &str, query: Query) -> Result<CountResponse> {
        #[derive(Serialize)]
        struct Req {
            query: Query,
        }
        let path = format!("/v1/indices/{}/_count", Self::seg(index));
        self.json(
            reqwest::Method::POST,
            &path,
            &[],
            Some(Self::body(&Req { query })?),
        )
        .await
    }

    pub async fn analyze(
        &self,
        index: &str,
        text: &str,
        field: Option<&str>,
        analyzer: Option<&str>,
    ) -> Result<AnalyzeResponse> {
        let mut body = BTreeMap::new();
        body.insert("text".to_string(), Value::String(text.to_string()));
        if let Some(f) = field {
            body.insert("field".to_string(), Value::String(f.to_string()));
        }
        if let Some(a) = analyzer {
            body.insert("analyzer".to_string(), Value::String(a.to_string()));
        }
        let path = format!("/v1/indices/{}/_analyze", Self::seg(index));
        self.json(reqwest::Method::POST, &path, &[], Some(Self::body(&body)?))
            .await
    }

    pub async fn explain(&self, index: &str, id: &str, query: Query) -> Result<ExplainResponse> {
        #[derive(Serialize)]
        struct Req {
            query: Query,
        }
        let path = format!(
            "/v1/indices/{}/_explain/{}",
            Self::seg(index),
            Self::seg(id)
        );
        self.json(
            reqwest::Method::POST,
            &path,
            &[],
            Some(Self::body(&Req { query })?),
        )
        .await
    }

    // ---- named queries ---------------------------------------------

    pub async fn list_named_queries(&self) -> Result<Value> {
        self.json(reqwest::Method::GET, "/v1/queries", &[], None)
            .await
    }

    pub async fn put_named_query(&self, name: &str, query: Value) -> Result<()> {
        let path = format!("/v1/queries/{}", Self::seg(name));
        self.nothing(reqwest::Method::PUT, &path, &[], Some(Self::body(&query)?))
            .await
    }

    pub async fn run_named_query(
        &self,
        name: &str,
        params: &BTreeMap<String, String>,
    ) -> Result<SearchResponse> {
        let q: Vec<(&str, String)> = Vec::new();
        let path = format!("/v1/queries/{}/_run", Self::seg(name));
        self.json(reqwest::Method::POST, &path, &q, Some(Self::body(params)?))
            .await
    }

    pub async fn delete_named_query(&self, name: &str) -> Result<()> {
        let path = format!("/v1/queries/{}", Self::seg(name));
        self.nothing(reqwest::Method::DELETE, &path, &[], None)
            .await
    }

    // ---- cluster ---------------------------------------------------

    pub async fn healthz(&self) -> Result<()> {
        self.nothing(reqwest::Method::GET, "/healthz", &[], None)
            .await
    }

    pub async fn readyz(&self) -> Result<()> {
        self.nothing(reqwest::Method::GET, "/readyz", &[], None)
            .await
    }

    pub async fn cluster_health(&self, index: Option<&str>) -> Result<Value> {
        let path = match index {
            Some(i) => format!("/v1/cluster/health/{}", Self::seg(i)),
            None => "/v1/cluster/health".to_string(),
        };
        self.json(reqwest::Method::GET, &path, &[], None).await
    }

    /// Prometheus exposition text, which is not JSON.
    pub async fn metrics(&self) -> Result<String> {
        let bytes = self
            .send(reqwest::Method::GET, "/metrics", &[], None)
            .await?;
        Ok(String::from_utf8_lossy(&bytes).into_owned())
    }

    pub async fn get_role(&self) -> Result<RoleResponse> {
        self.json(reqwest::Method::GET, "/v1/cluster/role", &[], None)
            .await
    }

    pub async fn set_role(&self, role: &str) -> Result<()> {
        let mut b = BTreeMap::new();
        b.insert("role", role);
        self.nothing(
            reqwest::Method::PUT,
            "/v1/cluster/role",
            &[],
            Some(Self::body(&b)?),
        )
        .await
    }

    pub async fn get_logging(&self) -> Result<LoggingResponse> {
        self.json(reqwest::Method::GET, "/v1/cluster/logging", &[], None)
            .await
    }

    pub async fn set_logging(&self, level: &str) -> Result<()> {
        let mut b = BTreeMap::new();
        b.insert("level", level);
        self.nothing(
            reqwest::Method::PUT,
            "/v1/cluster/logging",
            &[],
            Some(Self::body(&b)?),
        )
        .await
    }

    // ---- snapshots -------------------------------------------------

    pub async fn snapshot(&self) -> Result<Value> {
        self.json(reqwest::Method::POST, "/v1/_snapshot", &[], None)
            .await
    }

    pub async fn list_repositories(&self) -> Result<Value> {
        self.json(
            reqwest::Method::GET,
            "/v1/_snapshot/repositories",
            &[],
            None,
        )
        .await
    }

    pub async fn put_repository(&self, repo: &str, settings: Value) -> Result<()> {
        let path = format!("/v1/_snapshot/repositories/{}", Self::seg(repo));
        self.nothing(
            reqwest::Method::PUT,
            &path,
            &[],
            Some(Self::body(&settings)?),
        )
        .await
    }

    pub async fn delete_repository(&self, repo: &str) -> Result<()> {
        let path = format!("/v1/_snapshot/repositories/{}", Self::seg(repo));
        self.nothing(reqwest::Method::DELETE, &path, &[], None)
            .await
    }

    pub async fn backup(&self, repo: &str, name: &str) -> Result<Value> {
        let path = format!(
            "/v1/_snapshot/repositories/{}/backups/{}",
            Self::seg(repo),
            Self::seg(name)
        );
        self.json(reqwest::Method::PUT, &path, &[], None).await
    }

    pub async fn list_backups(&self, repo: &str) -> Result<Value> {
        let path = format!("/v1/_snapshot/repositories/{}/backups", Self::seg(repo));
        self.json(reqwest::Method::GET, &path, &[], None).await
    }

    pub async fn restore(&self, repo: &str, name: &str, indices: &[String]) -> Result<Value> {
        #[derive(Serialize)]
        struct Req<'a> {
            indices: &'a [String],
        }
        let path = format!(
            "/v1/_snapshot/repositories/{}/backups/{}/_restore",
            Self::seg(repo),
            Self::seg(name)
        );
        self.json(
            reqwest::Method::POST,
            &path,
            &[],
            Some(Self::body(&Req { indices })?),
        )
        .await
    }

    // ---- escape hatch ----------------------------------------------

    /// Any request at all, for endpoints this client does not wrap.
    pub async fn raw<T: DeserializeOwned>(
        &self,
        method: &str,
        path: &str,
        body: Option<Value>,
    ) -> Result<T> {
        let m = reqwest::Method::from_bytes(method.as_bytes())
            .map_err(|_| Error::Url(format!("bad method {method}")))?;
        let b = match body {
            Some(v) => Some(Self::body(&v)?),
            None => None,
        };
        self.json(m, path, &[], b).await
    }
}

#[derive(Debug, Clone)]
enum Body {
    Json(Vec<u8>),
    Ndjson(Vec<u8>),
}

#[cfg(test)]
mod tests;
