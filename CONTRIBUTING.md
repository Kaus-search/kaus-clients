# Contributing

Thank you for looking. This repository holds one client per language for the
Wagon search engine. The clients are independent — separate toolchains, separate
versions, separate releases — so a change usually touches one directory.

## Before you start

**The server is the specification.** Every route, field name and error type in
these clients is derived from the server's source, not from a document that
describes it. `crates/wagon-api/src/routes/mod.rs` has the route table,
`crates/wagon-core/src/` has the request and response types, and because those
types are serde-serialised they *are* the wire format. If a client disagrees
with the server, the client is wrong.

**No proprietary identifiers.** This repository is public. It carries no
hostnames, account numbers, index names, mappings or business logic from any
private deployment. Examples use `posts`, `localhost:8080` and made-up ids.

## Layout

```
clients/typescript   npm, @wagondb/client
clients/python       PyPI, wagon-client
clients/ruby         RubyGems, wagon-client
```

Each has its own README with the full API reference. Keep it current: the
reference is a table of methods against routes, and a new method that is not in
it will not be found.

## Running the tests

Every client has unit tests that mock the HTTP layer, and an integration suite
that runs against a real server and skips itself when none is reachable.

```bash
cd clients/typescript && npm install && npm test
cd clients/python     && pip install -e ".[dev]" && pytest
cd clients/ruby       && bundle install && bundle exec rake test
```

For the integration suites, build and run a server:

```bash
git clone https://github.com/wagondb/wagondb && cd wagondb
cargo build --release -p wagon-server
./target/release/wagond --data-dir /tmp/wagon-sdk-data --addr 127.0.0.1:8099 \
  --engine tantivy --no-cost-limits
```

and point the tests at it with `WAGON_URL=http://127.0.0.1:8099`. The default is
already that address, so usually there is nothing to set.

A change to a client's behaviour against the server needs an integration test.
Mocked tests prove the client sends what you meant; only a real server proves
you meant the right thing.

## Adding a route

When the server grows a route:

1. Read the handler. Note the exact path, the query parameters, the request
   body, the response body, and which errors it can return.
2. Decide whether repeating the call is harmless, and say so explicitly at the
   call site. This is the one decision the clients never infer. See below.
3. Add it to all three clients, or to one and open an issue for the others. A
   route in one client and not the others is worse than a route in none,
   because it makes the set look complete when it is not.
4. Add it to each README's reference table and to the route list in the root
   README.

## The retry rule

Retry reads and idempotent writes. Never retry a write that may already have
been applied.

Wagon applies every write as an event on an ordered log. There is no idempotency
key in the API and no de-duplication, so a request that reached the server was
applied — and a connection reset or a client-side timeout cannot tell you
whether it reached the server. Repeating `{"kind": "incr", "by": 1}` gives a
number that is wrong by one and that nothing afterwards will correct. A wrong
count is worse than a failed call.

So: every read is retried, and so is a write whose second application leaves the
same state — a delete, a `PUT` of a schema or a template, a role change.
`index`, `update`, `counters`, `bulk`, `promote`, `snapshot`, `backup` and
`restore` are not, ever, including on a connection failure.

If you add a route, pick a side deliberately and write a test that proves it.
Each client has one: "a counter bump is never retried, even on a connection
failure."

## Style

Match what is there. Comments explain *why* — the trade-off, the thing that bit
us, the server behaviour that forced a choice — not what the next line does. The
server's own source reads that way and these clients follow it.

Per language:

- **TypeScript**: `npm run typecheck` must pass under `strict`. No runtime
  dependencies; Node 18 is the floor.
- **Python**: `ruff check` and `mypy` must pass. `httpx` is the only
  dependency. Python 3.9 is the floor, so use `from __future__ import
  annotations` rather than 3.10 syntax at runtime.
- **Ruby**: `rubocop` must pass. Standard library only. Ruby 3.0 is the floor.

## Releasing

Maintainers only. Each client releases on a tag:

```
typescript-v0.1.0
python-v0.1.0
ruby-v0.1.0
```

`.github/workflows/release.yml` builds and publishes the matching client using
the `NPM_TOKEN`, `PYPI_TOKEN` and `RUBYGEMS_API_KEY` repository secrets. Bump
the version in the client's manifest in the same commit as the tag, and never
put a credential in a file.

## Reporting a problem

Open an issue with the client and version, the Wagon server version, the call you
made, and what came back. If the server answered, include the whole error body —
the `type` is the part that identifies it.
