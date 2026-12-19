# frozen_string_literal: true

# Integration tests against a real `kausd`.
#
# Skipped unless one is reachable. Point KAUS_URL at it; the default is
# http://127.0.0.1:8099.
#
#   kausd --data-dir /tmp/kaus-sdk-data --addr 127.0.0.1:8099 \
#         --engine tantivy --no-cost-limits

require_relative "test_helper"

class IntegrationTest < Minitest::Test
  URL = ENV.fetch("KAUS_URL", "http://127.0.0.1:8099")

  SCHEMA = {
    "id_field" => "id",
    "commit_interval_ms" => 200,
    "fields" => [
      Kaus.field("id", "keyword", fast: true),
      Kaus.field("title", "text", analyzer: "standard", positions: true),
      Kaus.field("author_id", "keyword", fast: true),
      Kaus.field("created_at", "date", fast: true),
      Kaus.field("published", "bool", fast: true)
    ],
    "counters" => [
      Kaus.counter("likes", "i64", default: 0),
      Kaus.counter("liked_by", "i64_set")
    ]
  }.freeze

  class << self
    attr_accessor :client, :index
  end

  def self.reachable?
    client = Kaus::Client.new(URL, read_timeout: 1.0,
                                   retry_policy: Kaus::RetryPolicy.new(retries: 0))
    client.health
    true
  rescue StandardError
    false
  ensure
    client&.close
  end

  REACHABLE = reachable?

  # One index and one pooled client for the whole class: making and dropping an
  # index per test would measure the index lifecycle, not the client.
  def setup
    skip "no kausd at #{URL}" unless REACHABLE
    return if self.class.client

    self.class.index = "rb_sdk_#{(Time.now.to_f * 1000).to_i}"
    self.class.client = Kaus::Client.new(URL, pool_size: 4)
    self.class.client.create_index(self.class.index, SCHEMA)
    seed(self.class.client, self.class.index)
    Minitest.after_run do
      self.class.client.delete_index(self.class.index)
      self.class.client.close
    end
  end

  def self.seed(client, index)
    client.index_document(index, {
                            "id" => "p1", "title" => "Hello world", "author_id" => "a1",
                            "created_at" => 1_765_000_000_000, "published" => true
                          }, refresh: true)
    client.index_document(index, {
                            "id" => "p2", "title" => "Hello again", "author_id" => "a2",
                            "created_at" => 1_765_000_500_000, "published" => true
                          }, refresh: true)
    client.counters(index, "p2", [Kaus.incr("likes", 100)])
  end

  def seed(client, index)
    self.class.seed(client, index)
  end

  def kaus
    self.class.client
  end

  def index
    self.class.index
  end

  def test_synonyms_expand_at_index_time
    # Ruby takes schemas as plain hashes, so `analyzers` was always
    # sendable -- but "sendable" is not "sent", and nothing proved the
    # path worked until this. No query option substitutes for a synonym
    # group: the expansion happens when the document is indexed.
    name = "#{index}_syn"
    kaus.create_index(name, {
                        "id_field" => "id",
                        "analyzers" => [{
                          "name" => "withsyn", "base" => "english",
                          "synonyms" => [%w[laptop notebook computer]]
                        }],
                        "fields" => [
                          { "name" => "id", "type" => "keyword" },
                          { "name" => "body", "type" => "text", "analyzer" => "withsyn" },
                          # The control: same words, the stock analyzer.
                          { "name" => "plain", "type" => "text" }
                        ]
                      })
    begin
      kaus.index_document(name, { "id" => "1", "body" => "a fast laptop",
                                  "plain" => "a fast laptop" }, refresh: true)
      kaus.index_document(name, { "id" => "2", "body" => "a slow desktop",
                                  "plain" => "a slow desktop" }, refresh: true)

      %w[laptop notebook computer].each do |needle|
        res = kaus.search(name, query: { type: "match", field: "body", text: needle })
        assert_equal 1, res["hits"].length, "#{needle} should reach the laptop"
        assert_equal "1", res["hits"][0]["id"]
      end

      # Without the analyzer the same word finds nothing, which is what
      # makes the three above mean something.
      control = kaus.search(name, query: { type: "match", field: "plain", text: "notebook" })
      assert_equal 0, control["hits"].length, "the stock analyzer must not expand"

      got = kaus.get_index(name)
      names = got["schema"]["analyzers"].map { |a| a["name"] }
      assert_equal ["withsyn"], names
    ensure
      kaus.delete_index(name)
    end
  end

  def test_create_is_a_noop_when_the_schema_is_identical
    assert_equal false, kaus.create_index(index, SCHEMA)["created"]
    assert_includes kaus.list_indices, index
    assert kaus.index_exists?(index)
    refute kaus.index_exists?("#{index}_nope")
  end

  def test_index_and_search
    found = kaus.search(index, query: { type: "match", field: "title", text: "hello" },
                               source: ["title"])
    assert_equal 2, found["total"]
    assert_includes found["hits"].map { |h| h["source"]["title"] }, "Hello world"
  end

  def test_a_counter_changes_the_ranking_without_a_reindex
    # No refresh after the counter bump: counters are read live during scoring.
    ranked = kaus.search(index, query: {
                           type: "script_score",
                           query: { type: "match", field: "title", text: "hello" },
                           expr: 'score() * saturation(counter("likes"), 50.0)',
                           mode: "replace"
                         })
    assert_equal "p2", ranked["hits"][0]["id"]
    assert_operator ranked["hits"][0]["score"], :>, ranked["hits"][1]["score"]
  end

  def test_counter_sets_and_params_reach_the_expression
    kaus.counters(index, "p1", [{ "kind" => "add_to_set", "name" => "liked_by",
                                  "values" => [7, 9] }])
    out = kaus.search(index,
                      query: {
                        type: "script_filter",
                        query: { type: "match_all" },
                        expr: 'contains(counter("liked_by"), param("viewer"))'
                      },
                      params: { "viewer" => 7 })
    assert_equal(["p1"], out["hits"].map { |h| h["id"] })
  end

  def test_update_and_upsert
    out = kaus.update(index, "p3", [Kaus.set_field("title", "Third")],
                      upsert: {
                        "id" => "p3", "title" => "Third", "author_id" => "a1",
                        "created_at" => 1_765_001_000_000, "published" => false
                      }, refresh: true)
    assert_includes %w[created updated], out["result"]

    kaus.update(index, "p3", [Kaus.set_field("published", true)], refresh: true)
    assert_equal true, kaus.get_document(index, "p3")["source"]["published"]
  end

  def test_bulk_reports_a_result_per_item
    out = kaus.bulk(index, [
                      { "op" => "index",
                        "doc" => { "id" => "b1", "title" => "Bulk one", "author_id" => "a3",
                                   "created_at" => 1, "published" => true } },
                      { "op" => "index",
                        "doc" => { "id" => "b2", "title" => "Bulk two", "author_id" => "a3",
                                   "created_at" => 2, "published" => true } },
                      { "op" => "counters", "id" => "b1", "ops" => [Kaus.incr("likes", 5)] }
                    ], refresh: true)
    assert_equal false, out["errors"]
    assert_equal([0, 1, 2], out["items"].map { |i| i["item"] })
  end

  def test_bulk_fails_one_item_without_failing_the_batch
    out = kaus.bulk(index, [
                      { "op" => "index",
                        "doc" => { "id" => "ok1", "title" => "Fine", "author_id" => "a4",
                                   "created_at" => 3, "published" => true } },
                      { "op" => "index",
                        "doc" => { "id" => "bad", "title" => "Wrong", "author_id" => "a4",
                                   "created_at" => "not-a-date", "published" => true } }
                    ], refresh: true)
    assert_equal true, out["errors"]
    assert_nil out["items"][0]["error"]
    refute_nil out["items"][1]["error"]["type"]
  end

  def test_count_mget_and_the_document_store
    assert_operator kaus.count(index, { "type" => "term", "field" => "published",
                                        "value" => true })["count"], :>=, 2

    many = kaus.mget(index, %w[p1 missing])
    assert_equal true, many["docs"][0]["found"]
    assert_equal false, many["docs"][1]["found"]

    assert_nil kaus.get_document?(index, "missing")
    assert_raises(Kaus::DocNotFound) { kaus.get_document(index, "missing") }
  end

  def test_collapse_and_aggregations
    collapsed = kaus.search(index, query: { type: "match_all" },
                                   collapse: { field: "author_id", inner_hits: 2 },
                                   size: 10, source: ["author_id"])
    authors = collapsed["hits"].map { |h| h["source"]["author_id"] }
    assert_equal authors.uniq.length, authors.length

    agg = kaus.search(index, query: { type: "match_all" }, size: 0, aggs: {
                        by_author: { type: "terms", field: "author_id", size: 10 },
                        authors: { type: "cardinality", field: "author_id" }
                      })
    assert agg["aggs"]["by_author"]
    assert agg["aggs"]["authors"]
  end

  def test_analyze_and_explain
    tokens = kaus.analyze(index, "Hello World", field: "title")
    assert_equal(%w[hello world], tokens["tokens"].map { |t| t["token"] })

    why = kaus.explain(index, "p1", query: { type: "match", field: "title", text: "hello" })
    assert_equal true, why["matched"]
  end

  def test_named_queries
    name = "#{index}_feed"
    kaus.put_named_query(name, {
                           index: index,
                           description: "engagement ranking",
                           defaults: { "boost" => 1 },
                           template: {
                             index: index,
                             query: {
                               type: "script_score",
                               query: { type: "match_all" },
                               expr: 'saturation(counter("likes"), 50.0) * param("boost")',
                               mode: "replace"
                             },
                             size: 5
                           }
                         })
    assert(kaus.list_named_queries.any? { |q| q["name"] == name })
    refute_empty kaus.run_named_query(name, { "boost" => 2 })["hits"]
    assert_equal true, kaus.delete_named_query(name)["deleted"]
  end

  def test_scan_pages_with_a_cursor
    ids = kaus.scan(index, { query: { type: "match_all" } }, page_size: 2).map { |h| h["id"] }
    assert_operator ids.length, :>=, 2
    assert_equal ids.uniq.length, ids.length
  end

  def test_errors_carry_the_server_type
    assert_raises(Kaus::IndexNotFound) { kaus.search("#{index}_nope") }

    e = assert_raises(Kaus::APIError) do
      kaus.index_document(index, { "id" => "p1" }, if_version: 0)
    end
    assert_equal 409, e.status

    e = assert_raises(Kaus::APIError) do
      kaus.search(index, query: { type: "script_score", query: { type: "match_all" },
                                  expr: "nope(" })
    end
    assert_equal 400, e.status
  end

  def test_operations
    assert_equal "ok", kaus.health["status"]
    assert_equal true, kaus.ready["ready"]
    assert_equal "green", kaus.cluster_health["status"]
    assert_includes %w[leader follower], kaus.role["role"]

    level = kaus.logging["level"]
    kaus.set_logging("debug")
    assert_equal "debug", kaus.logging["level"]
    kaus.set_logging(level)

    assert_match(/# (HELP|TYPE)/, kaus.metrics)
  end

  def test_delete_and_snapshot
    kaus.index_document(index, { "id" => "doomed", "title" => "Bye", "author_id" => "a9",
                                 "created_at" => 4, "published" => true }, refresh: true)
    assert_equal "deleted", kaus.delete_document(index, "doomed", refresh: true)["result"]
    assert_nil kaus.get_document?(index, "doomed")
    refute_empty kaus.snapshot["snapshot"]
  end

  def test_the_escape_hatch_reaches_the_elasticsearch_surface
    es = kaus.raw("POST", "/#{index}/_search", body: { query: { match_all: {} } },
                                               idempotent: true)
    assert_operator es["hits"]["total"]["value"], :>=, 1

    # `_cat` is plain text, so it needs raw_text rather than raw.
    assert_match(/green|yellow|red/, kaus.raw_text("GET", "/_cat/health", idempotent: true))
  end

  def test_the_pool_is_reused_across_many_calls
    # 50 calls through a pool of 4: if a connection were opened per call this
    # would still pass, but it is the shape the pool exists for, and a pool
    # that leaked a connection per call would exhaust and raise.
    50.times { kaus.health }
    assert_equal "ok", kaus.health["status"]
  end

  def test_concurrent_calls_do_not_share_a_connection
    results = 8.times.map do
      Thread.new { kaus.search(index, query: { type: "match_all" }, size: 1)["total"] }
    end.map(&:value)
    assert_equal 8, results.length
    results.each { |total| assert_operator total, :>=, 1 }
  end
end
