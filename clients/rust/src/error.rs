//! What can go wrong, as values you can match on.
//!
//! The server answers a failure with a JSON body carrying a `type` and a
//! `reason`. Matching on an HTTP status loses that, and matching on the
//! reason string means your error handling breaks when someone improves
//! the wording. So the status and the server's own type both become
//! variants here, and the body is kept for the cases where you want it.

use std::fmt;

/// An error from a Wagon call.
#[derive(Debug)]
pub enum Error {
    /// The index does not exist.
    IndexNotFound(ApiError),
    /// The document does not exist.
    DocNotFound(ApiError),
    /// `if_version` did not match the document's current version. Re-read
    /// and retry: somebody else wrote between your read and your write.
    VersionConflict(ApiError),
    /// The thing you tried to create is already there.
    AlreadyExists(ApiError),
    /// This node is not the leader of that shard, so the write was not
    /// applied -- here or anywhere.
    ///
    /// A 409 like [`Error::VersionConflict`], and the opposite situation.
    /// A version conflict means somebody else's write landed and yours did
    /// not, so you re-read and decide again. This means *no* write landed:
    /// the record was discarded by every node. Retrying the same write
    /// against the current leader is correct and safe, and re-reading
    /// first would show you nothing new.
    NotLeader(ApiError),
    /// The stored query does not exist.
    QueryNotFound(ApiError),
    /// The request was malformed. Retrying will not help.
    BadRequest(ApiError),
    /// No credentials, or they were not accepted.
    Unauthenticated(ApiError),
    /// Authenticated, but not allowed to do this.
    Forbidden(ApiError),
    /// The query would cost more than the server's limits allow. Narrow it
    /// rather than retrying it.
    TooCostly(ApiError),
    /// Rate limited. `retry_after` is the server's own advice, in seconds,
    /// when it gave any.
    TooManyRequests {
        error: ApiError,
        retry_after: Option<u64>,
    },
    /// The server took too long.
    ServerTimeout(ApiError),
    /// The server failed. Safe to retry a read; a write may have landed.
    ServerError(ApiError),
    /// Some other non-success status.
    Status(ApiError),
    /// The request never reached a server, or the connection died.
    Connection(reqwest::Error),
    /// The response was not what this client can parse.
    Decode(serde_json::Error),
    /// The URL could not be built from the pieces given.
    Url(String),
}

/// The server's own account of a failure.
///
/// wagond wraps it: `{"error": {"type": "bad_request", "message": "..."}}`.
/// Reading `type` and `reason` off the top level -- the Elasticsearch
/// shape -- parses without complaint and leaves both fields empty, which
/// is how a client ends up reporting `HTTP 400` and nothing else while the
/// server was explaining exactly what was wrong.
#[derive(Debug, Clone, Default)]
pub struct ApiError {
    /// HTTP status. Not from the body; filled in by the client.
    pub status: u16,
    /// The server's machine-readable error type, when it sent one.
    pub r#type: String,
    /// The server's human-readable explanation.
    pub reason: String,
    /// The whole body, for anything the fields above did not capture.
    pub body: String,
}

/// The envelope wagond actually sends.
#[derive(Debug, Default, serde::Deserialize)]
struct Envelope {
    #[serde(default)]
    error: Option<Inner>,
    // Tolerated for a server, or a proxy, that answers flat instead.
    #[serde(default)]
    r#type: String,
    #[serde(default)]
    reason: String,
    #[serde(default)]
    message: String,
}

#[derive(Debug, Default, serde::Deserialize)]
struct Inner {
    #[serde(default)]
    r#type: String,
    #[serde(default)]
    message: String,
    #[serde(default)]
    reason: String,
}

impl fmt::Display for ApiError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        if self.reason.is_empty() {
            write!(f, "HTTP {}", self.status)
        } else if self.r#type.is_empty() {
            write!(f, "HTTP {}: {}", self.status, self.reason)
        } else {
            write!(f, "HTTP {} {}: {}", self.status, self.r#type, self.reason)
        }
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::IndexNotFound(e) => write!(f, "index not found: {e}"),
            Error::DocNotFound(e) => write!(f, "document not found: {e}"),
            Error::VersionConflict(e) => write!(f, "version conflict: {e}"),
            Error::AlreadyExists(e) => write!(f, "already exists: {e}"),
            Error::NotLeader(e) => write!(f, "not the leader: {e}"),
            Error::QueryNotFound(e) => write!(f, "stored query not found: {e}"),
            Error::BadRequest(e) => write!(f, "bad request: {e}"),
            Error::Unauthenticated(e) => write!(f, "unauthenticated: {e}"),
            Error::Forbidden(e) => write!(f, "forbidden: {e}"),
            Error::TooCostly(e) => write!(f, "too costly: {e}"),
            Error::TooManyRequests { error, .. } => write!(f, "too many requests: {error}"),
            Error::ServerTimeout(e) => write!(f, "server timeout: {e}"),
            Error::ServerError(e) => write!(f, "server error: {e}"),
            Error::Status(e) => write!(f, "{e}"),
            Error::Connection(e) => write!(f, "connection failed: {e}"),
            Error::Decode(e) => write!(f, "could not decode the response: {e}"),
            Error::Url(s) => write!(f, "bad url: {s}"),
        }
    }
}

impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Error::Connection(e) => Some(e),
            Error::Decode(e) => Some(e),
            _ => None,
        }
    }
}

impl From<reqwest::Error> for Error {
    fn from(e: reqwest::Error) -> Self {
        Error::Connection(e)
    }
}

impl From<serde_json::Error> for Error {
    fn from(e: serde_json::Error) -> Self {
        Error::Decode(e)
    }
}

impl Error {
    /// The server's account of the failure, when the failure came from a
    /// server at all.
    pub fn api(&self) -> Option<&ApiError> {
        match self {
            Error::IndexNotFound(e)
            | Error::DocNotFound(e)
            | Error::VersionConflict(e)
            | Error::AlreadyExists(e)
            | Error::NotLeader(e)
            | Error::QueryNotFound(e)
            | Error::BadRequest(e)
            | Error::Unauthenticated(e)
            | Error::Forbidden(e)
            | Error::TooCostly(e)
            | Error::ServerTimeout(e)
            | Error::ServerError(e)
            | Error::Status(e) => Some(e),
            Error::TooManyRequests { error, .. } => Some(error),
            _ => None,
        }
    }

    /// HTTP status, when there was a response.
    pub fn status(&self) -> Option<u16> {
        self.api().map(|e| e.status)
    }

    /// Whether sending the same request again could plausibly succeed.
    ///
    /// A 400 is not retryable however many times you send it; a 503 is. The
    /// client already retries these itself, so this is for callers building
    /// their own policy on top.
    ///
    /// [`Error::NotLeader`] counts, and is the only 409 that does: the
    /// server states that the write reached no node, so sending it again
    /// cannot apply it twice. A [`Error::VersionConflict`] is the opposite
    /// and is deliberately excluded -- retrying one blindly overwrites
    /// whatever the other writer put there.
    pub fn is_retryable(&self) -> bool {
        matches!(
            self,
            Error::Connection(_)
                | Error::ServerTimeout(_)
                | Error::ServerError(_)
                | Error::NotLeader(_)
                | Error::TooManyRequests { .. }
        )
    }

    /// Build the right variant from a status and body.
    pub(crate) fn from_response(status: u16, body: String, retry_after: Option<u64>) -> Error {
        let env: Envelope = serde_json::from_str(&body).unwrap_or_default();
        let (kind, reason) = match env.error {
            Some(i) => {
                let r = if i.message.is_empty() {
                    i.reason
                } else {
                    i.message
                };
                (i.r#type, r)
            }
            None => {
                let r = if env.message.is_empty() {
                    env.reason
                } else {
                    env.message
                };
                (env.r#type, r)
            }
        };
        let api = ApiError {
            status,
            r#type: kind,
            reason,
            body,
        };

        // The server's own error type first, where it sent one: two
        // different 404s (no such index, no such document) are different
        // things to handle, and only the body distinguishes them.
        match api.r#type.as_str() {
            "index_not_found" => return Error::IndexNotFound(api),
            "document_not_found" | "doc_not_found" => return Error::DocNotFound(api),
            "version_conflict" => return Error::VersionConflict(api),
            // Both of these are 409s, so the status fallback below would
            // call them version conflicts and send the caller off to
            // re-read a document that nobody changed.
            "not_leader" => return Error::NotLeader(api),
            "query_not_found" => return Error::QueryNotFound(api),
            "already_exists" | "index_already_exists" => return Error::AlreadyExists(api),
            "too_costly" | "cost_limit_exceeded" => return Error::TooCostly(api),
            _ => {}
        }

        match status {
            400 | 422 => Error::BadRequest(api),
            401 => Error::Unauthenticated(api),
            403 => Error::Forbidden(api),
            404 => Error::DocNotFound(api),
            409 => Error::VersionConflict(api),
            429 => Error::TooManyRequests {
                error: api,
                retry_after,
            },
            504 => Error::ServerTimeout(api),
            s if s >= 500 => Error::ServerError(api),
            _ => Error::Status(api),
        }
    }
}

/// Shorthand for this client's results.
pub type Result<T> = std::result::Result<T, Error>;
