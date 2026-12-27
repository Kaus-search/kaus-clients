# frozen_string_literal: true

require "json"
require "uri"

require_relative "errors"
require_relative "transport"

module Wagon
  # A Wagon client with a pooled, keep-alive connection to one node.
  #
  # Make it once and keep it. Opening a TCP connection per search is the thing
  # this gem exists to prevent.
  #
  #   wagon = Wagon::Client.new("http://localhost:8080")
  #   wagon.counters("posts", "p1", [Wagon.incr("likes")])
  #   wagon.search("posts", query: { type: "match_all" })
  #
  # Or with a block, which closes the pool afterwards:
  #
  #   Wagon::Client.open("http://localhost:8080") { |wagon| wagon.list_indices }
  class Client
    def self.open(url, **options)
      client = new(url, **options)
      return client unless block_given?

      begin
        yield client
      ensure
        client.close
      end
    end

    def initialize(url, **options)
      @transport = Transport.new(url, **options)
    end

    # Close every pooled connection.
    def close
      @transport.close
    end

    # ------------------------------------------------------------ indices ---

    # +GET /v1/indices+
    def list_indices
      @transport.json(method: "GET", path: "/v1/indices", idempotent: true).fetch("indices")
    end

    # +PUT /v1/indices/{index}+ -- create an index from a schema.
    #
    # Re-sending the identical schema is a no-op and comes back with
    # <tt>"created" => false</tt>; a different one is a 409.
    def create_index(index, schema)
      body = stringify(schema)
      body["name"] ||= index
      @transport.json(method: "PUT", path: "/v1/indices/#{esc(index)}", body: body,
                      idempotent: true)
    end

    # +GET /v1/indices/{index}+ -- schema and stats.
    def get_index(index)
      @transport.json(method: "GET", path: "/v1/indices/#{esc(index)}", idempotent: true)
    end

    # +DELETE /v1/indices/{index}+
    def delete_index(index)
      @transport.json(method: "DELETE", path: "/v1/indices/#{esc(index)}", idempotent: true)
    end

    # True when the index exists. Any other error is re-raised.
    def index_exists?(index)
      get_index(index)
      true
    rescue IndexNotFound
      false
    end

    # +PUT /v1/indices/{index}/_schema+ -- adopt a new placement.
    #
    # Everything but +shard_nodes+ must match the schema already there.
    def put_schema(index, schema)
      body = stringify(schema)
      body["name"] ||= index
      @transport.json(method: "PUT", path: "/v1/indices/#{esc(index)}/_schema", body: body,
                      idempotent: true)
    end

    # ------------------------------------------------------------- writes ---

    # +POST /v1/indices/{index}/_doc+ -- index a document.
    #
    # Replaces any document with the same id. With +if_version+ it is a
    # compare-and-set; +0+ requires the document be absent. Never retried.
    def index_document(index, doc, refresh: nil, if_version: nil)
      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_doc",
                      params: write_params(refresh, if_version), body: doc,
                      idempotent: false)
    end

    # +POST /v1/indices/{index}/_update+ -- field-level update.
    def update(index, id, ops, upsert: nil, refresh: nil)
      body = { "id" => id, "ops" => ops }
      body["upsert"] = upsert if upsert
      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_update",
                      params: write_params(refresh), body: body, idempotent: false)
    end

    # +POST /v1/indices/{index}/_counters+ -- in-place counter ops.
    #
    # The thing Wagon is for: a like or a view mutates a column, with no reindex
    # and no commit, and it is read live during scoring. Never retried, because
    # +incr+ applied twice is a wrong number nothing afterwards will correct.
    def counters(index, id, ops, refresh: nil)
      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_counters",
                      params: write_params(refresh), body: { "id" => id, "ops" => ops },
                      idempotent: false)
    end

    # +DELETE /v1/indices/{index}/_doc/{id}+
    def delete_document(index, id, refresh: nil)
      @transport.json(method: "DELETE", path: "/v1/indices/#{esc(index)}/_doc/#{esc(id)}",
                      params: write_params(refresh), idempotent: true)
    end

    # +POST /v1/indices/{index}/_bulk+ -- newline-delimited operations.
    #
    # A bad item fails that item only. The HTTP status is 200 even when half
    # the batch was refused, so check <tt>"errors"</tt>.
    def bulk(index, ops, refresh: nil)
      lines = ops.map { |op| JSON.generate(op) }
      raise ArgumentError, "bulk needs at least one operation" if lines.empty?

      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_bulk",
                      params: write_params(refresh),
                      raw_body: ["#{lines.join("\n")}\n", "application/x-ndjson"],
                      idempotent: false)
    end

    # +POST /v1/indices/{index}/_refresh+ -- commit now.
    def refresh(index)
      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_refresh",
                      idempotent: true)
    end

    # -------------------------------------------------------------- reads ---

    # +POST /v1/indices/{index}/_search+
    #
    # The request body is passed through as given, with +index+ filled in.
    #
    #   wagon.search("posts", query: { type: "match", field: "title", text: "hello" }, size: 5)
    def search(index, request = {}, routing: nil, search_type: nil,
               allow_partial_search_results: nil, **rest)
      body = stringify(request).merge(stringify(rest))
      body["index"] = index
      @transport.json(
        method: "POST", path: "/v1/indices/#{esc(index)}/_search",
        params: {
          "routing" => routing,
          "search_type" => search_type,
          "allow_partial_search_results" => allow_partial_search_results
        },
        body: body, idempotent: true
      )
    end

    # Walk every hit, a page at a time, using the server's cursor.
    #
    # Yields each hit; returns an Enumerator without a block.
    #
    # An empty cursor opens the iteration. The token carries the reader
    # generation, so *a commit invalidates it*: on an index taking writes with
    # the default 1000ms commit interval a cursor lives about a second, and the
    # next page comes back 400. This is for iterating a quiet index, not for
    # paging a live feed.
    def scan(index, request = {}, page_size: 100, **options, &block)
      return enum_for(:scan, index, request, page_size: page_size, **options) unless block_given?

      body = stringify(request)
      cursor = body["cursor"] || ""
      body["size"] = page_size
      loop do
        body["cursor"] = cursor
        page = search(index, body, **options)
        hits = page["hits"] || []
        hits.each(&block)
        cursor = page["cursor"]
        break if cursor.nil? || cursor.empty? || hits.empty?
      end
    end

    # +POST /v1/indices/{index}/_count+
    def count(index, query = nil)
      body = query ? { "query" => query } : {}
      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_count", body: body,
                      idempotent: true)
    end

    # +POST /v1/indices/{index}/_analyze+ -- what the analyzer does to this text.
    def analyze(index, text, field: nil, analyzer: nil)
      body = { "text" => text }
      body["field"] = field if field
      body["analyzer"] = analyzer if analyzer
      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_analyze", body: body,
                      idempotent: true)
    end

    # +POST /v1/indices/{index}/_explain+ -- why a document scored what it did.
    def explain(index, id, query: nil, params: nil)
      body = { "id" => id }
      body["query"] = query if query
      body["params"] = params if params
      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_explain", body: body,
                      idempotent: true)
    end

    # +GET /v1/indices/{index}/_doc/{id}+ -- document-store read.
    #
    # Immediately consistent: it does not wait for a commit. A missing document
    # is a 404, so this raises DocNotFound.
    def get_document(index, id)
      @transport.json(method: "GET", path: "/v1/indices/#{esc(index)}/_doc/#{esc(id)}",
                      idempotent: true)
    end

    # #get_document, with a missing document as +nil+.
    def get_document?(index, id)
      get_document(index, id)
    rescue DocNotFound
      nil
    end

    # +POST /v1/indices/{index}/_mget+. Missing ids come back +found: false+.
    def mget(index, ids)
      raise ArgumentError, "mget needs at least one id" if ids.empty?

      @transport.json(method: "POST", path: "/v1/indices/#{esc(index)}/_mget",
                      body: { "ids" => ids }, idempotent: true)
    end

    # ------------------------------------------------------- named queries ---

    # +GET /v1/q+
    def list_named_queries
      @transport.json(method: "GET", path: "/v1/q", idempotent: true).fetch("queries")
    end

    # +PUT /v1/q/{name}+ -- register or replace a template.
    #
    # Checked against the server's SearchRequest here, so a typo fails at
    # registration rather than on the first call.
    def put_named_query(name, query)
      body = stringify(query)
      body["name"] = name
      @transport.json(method: "PUT", path: "/v1/q/#{esc(name)}", body: body, idempotent: true)
    end

    # +GET /v1/q/{name}?...+ -- run it.
    #
    # +from+, +size+, +timeout_ms+ and +cursor+ override the template's own
    # values, so those four names are reserved.
    def run_named_query(name, params = {})
      @transport.json(method: "GET", path: "/v1/q/#{esc(name)}", params: params, idempotent: true)
    end

    # +DELETE /v1/q/{name}+
    def delete_named_query(name)
      @transport.json(method: "DELETE", path: "/v1/q/#{esc(name)}", idempotent: true)
    end

    # ------------------------------------------------------------- cluster ---

    # +GET /v1/_cluster/role+ -- whether this node accepts writes.
    def role
      @transport.json(method: "GET", path: "/v1/_cluster/role", idempotent: true)
    end

    # +PUT /v1/_cluster/role+. Not persisted across a restart.
    def role=(value)
      set_role(value)
    end

    # +PUT /v1/_cluster/role+ -- +"leader"+ or +"follower"+.
    def set_role(value)
      @transport.json(method: "PUT", path: "/v1/_cluster/role", body: { "role" => value },
                      idempotent: true)
    end

    # +POST /v1/_cluster/promote+ -- take over shards whose leader is gone.
    #
    # Refused while the current leader answers a health check, unless +force+.
    # Not retried: leadership moves, so the second ask is not the same question.
    def promote(index, shard: nil, force: false)
      body = { "index" => index, "force" => force }
      body["shard"] = shard unless shard.nil?
      @transport.json(method: "POST", path: "/v1/_cluster/promote", body: body, idempotent: false)
    end

    # +GET /v1/_logging+ -- the log filter in force.
    def logging
      @transport.json(method: "GET", path: "/v1/_logging", idempotent: true)
    end

    # +PUT /v1/_logging+ -- a level, or a full +RUST_LOG+-style directive.
    def set_logging(level)
      @transport.json(method: "PUT", path: "/v1/_logging", body: { "level" => level },
                      idempotent: true)
    end

    # +GET /healthz+ -- liveness. Never touches the engine.
    def health
      @transport.json(method: "GET", path: "/healthz", idempotent: true)
    end

    # +GET /readyz+. +nil+ while the node is still 503.
    def ready
      @transport.json(method: "GET", path: "/readyz", idempotent: true)
    rescue APIError => e
      raise unless e.status == 503

      nil
    end

    # +GET /_cluster/health+ -- the whole cluster, one liveness probe per node.
    #
    # Not the endpoint to poll from a kubelet; #health is.
    def cluster_health(index = nil)
      path = index ? "/_cluster/health/#{esc(index)}" : "/_cluster/health"
      @transport.json(method: "GET", path: path, idempotent: true)
    end

    # +GET /metrics+ -- Prometheus text.
    def metrics
      @transport.text(method: "GET", path: "/metrics", idempotent: true)
    end

    # ----------------------------------------------------------- snapshots ---

    # +POST /v1/_snapshot+ -- take a local snapshot now.
    def snapshot
      @transport.json(method: "POST", path: "/v1/_snapshot", idempotent: false)
    end

    # +GET /v1/_snapshot+ -- every registered repository.
    def list_repositories
      @transport.json(method: "GET", path: "/v1/_snapshot", idempotent: true)
    end

    # +PUT /v1/_snapshot/{repo}+ -- register a repository.
    def put_repository(repo, body)
      @transport.json(method: "PUT", path: "/v1/_snapshot/#{esc(repo)}", body: body,
                      idempotent: true)
    end

    # +GET /v1/_snapshot/{repo}+
    def get_repository(repo)
      @transport.json(method: "GET", path: "/v1/_snapshot/#{esc(repo)}", idempotent: true)
    end

    # +DELETE /v1/_snapshot/{repo}+ -- forget it. The backups are left alone.
    def delete_repository(repo)
      @transport.json(method: "DELETE", path: "/v1/_snapshot/#{esc(repo)}", idempotent: true)
    end

    # +PUT /v1/_snapshot/{repo}/{name}+ -- back every index up.
    def backup(repo, name)
      @transport.json(method: "PUT", path: "/v1/_snapshot/#{esc(repo)}/#{esc(name)}",
                      idempotent: false)
    end

    # +GET /v1/_snapshot/{repo}/_all+ -- what is in a repository.
    #
    # The server ignores the name segment and always lists everything, so this
    # takes no name.
    def list_backups(repo)
      @transport.json(method: "GET", path: "/v1/_snapshot/#{esc(repo)}/_all", idempotent: true)
    end

    # +DELETE /v1/_snapshot/{repo}/{name}+
    def delete_backup(repo, name)
      @transport.json(method: "DELETE", path: "/v1/_snapshot/#{esc(repo)}/#{esc(name)}",
                      idempotent: true)
    end

    # +POST /v1/_snapshot/{repo}/{name}/_restore+.
    #
    # Will not restore over an index that exists.
    def restore(repo, name, indices: nil)
      body = {}
      body["indices"] = indices if indices
      @transport.json(method: "POST", path: "/v1/_snapshot/#{esc(repo)}/#{esc(name)}/_restore",
                      body: body, idempotent: false)
    end

    # --------------------------------------------------------- escape hatch ---

    # Any route this client does not wrap, including the
    # Elasticsearch-compatible surface at +/{index}/_search+, +/_bulk+ and the
    # +_cat+ endpoints.
    #
    # +idempotent+ decides whether it is retried and defaults to false. Say
    # true only when repeating the call cannot change the result.
    def raw(method, path, params: nil, body: nil, idempotent: false)
      @transport.json(method: method, path: path, params: params, body: body,
                      idempotent: idempotent)
    end

    # #raw, without parsing the answer as JSON.
    #
    # The +_cat+ endpoints and +/metrics+ answer in plain text, so #raw would
    # raise on them.
    def raw_text(method, path, params: nil, body: nil, idempotent: false)
      @transport.text(method: method, path: path, params: params, body: body,
                      idempotent: idempotent)
    end

    private

    def esc(segment)
      URI.encode_www_form_component(segment.to_s).gsub("+", "%20")
    end

    def write_params(refresh, if_version = nil)
      params = {}
      unless refresh.nil?
        params["refresh"] = case refresh
                            when "wait_for", :wait_for then "wait_for"
                            when true then "true"
                            else "false"
                            end
      end
      params["if_version"] = if_version unless if_version.nil?
      params
    end

    # Accept symbol keys everywhere and send string keys on the wire.
    def stringify(value)
      case value
      when Hash then value.each_with_object({}) { |(k, v), out| out[k.to_s] = stringify(v) }
      when Array then value.map { |v| stringify(v) }
      when Symbol then value.to_s
      else value
      end
    end
  end
end
