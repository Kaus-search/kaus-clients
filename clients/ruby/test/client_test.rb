# frozen_string_literal: true

require_relative "test_helper"

class ClientTest < Minitest::Test
  # ---------------------------------------------------------------- routes ---

  def test_create_index_fills_the_name_from_the_path
    kaus, rec = client_with([answer(201, { "acknowledged" => true, "index" => "posts",
                                           "created" => true })])
    out = kaus.create_index("posts", fields: [Kaus.field(:id, :keyword, fast: true)])
    assert_equal "PUT", rec.calls[0].method
    assert_equal "/v1/indices/posts", rec.calls[0].path
    assert_equal "posts", JSON.parse(rec.calls[0].body)["name"]
    assert_equal true, out["created"]
  end

  def test_symbol_keys_are_sent_as_strings
    kaus, rec = client_with([answer(201, {})])
    kaus.create_index("posts", fields: [{ name: :title, type: :text }])
    body = JSON.parse(rec.calls[0].body)
    assert_equal({ "name" => "title", "type" => "text" }, body["fields"][0])
  end

  def test_index_document_sends_refresh_and_if_version
    kaus, rec = client_with([answer(201, {})])
    kaus.index_document("posts", { "id" => "p1" }, refresh: true, if_version: 0)
    assert_equal "/v1/indices/posts/_doc?refresh=true&if_version=0", rec.calls[0].path
  end

  def test_wait_for_is_spelled_the_way_the_server_parses_it
    kaus, rec = client_with([answer(200, {})])
    kaus.counters("posts", "p1", [Kaus.incr("likes")], refresh: :wait_for)
    assert_includes rec.calls[0].path, "refresh=wait_for"
    assert_equal({ "id" => "p1", "ops" => [{ "kind" => "incr", "name" => "likes", "by" => 1 }] },
                 JSON.parse(rec.calls[0].body))
  end

  def test_bulk_sends_ndjson_not_a_json_array
    kaus, rec = client_with([answer(200, { "took_ms" => 1, "errors" => false, "items" => [] })])
    kaus.bulk("posts", [
                { "op" => "index", "doc" => { "id" => "a" } },
                { "op" => "counters", "id" => "a", "ops" => [Kaus.incr("views", 2)] }
              ])
    assert_equal "application/x-ndjson", rec.calls[0]["content-type"]
    lines = rec.calls[0].body.strip.split("\n")
    assert_equal(%w[index counters], lines.map { |l| JSON.parse(l)["op"] })
  end

  def test_bulk_with_no_operations_is_a_client_side_error
    kaus, = client_with([answer(200, {})])
    assert_raises(ArgumentError) { kaus.bulk("posts", []) }
  end

  def test_search_fills_the_index_into_the_body
    kaus, rec = client_with([answer(200, { "hits" => [] })])
    kaus.search("posts", query: { type: "match_all" }, size: 2)
    body = JSON.parse(rec.calls[0].body)
    assert_equal "posts", body["index"]
    assert_equal({ "type" => "match_all" }, body["query"])
    assert_equal 2, body["size"]
  end

  def test_search_passes_routing_in_the_url
    kaus, rec = client_with([answer(200, { "hits" => [] })])
    kaus.search("posts", { query: { type: "match_all" } }, routing: "tenant-1")
    assert_includes rec.calls[0].path, "routing=tenant-1"
  end

  def test_path_segments_are_escaped
    kaus, rec = client_with([answer(200, {})])
    kaus.get_document("my index", "a/b")
    assert_equal "/v1/indices/my%20index/_doc/a%2Fb", rec.calls[0].path
  end

  def test_list_backups_asks_for_all_because_the_server_ignores_the_name
    kaus, rec = client_with([answer(200, { "snapshots" => [] })])
    kaus.list_backups("backups")
    assert_equal "/v1/_snapshot/backups/_all", rec.calls[0].path
  end

  # ---------------------------------------------------------------- errors ---

  def test_index_not_found_carries_type_and_status
    kaus, = client_with([answer(404, { "error" => { "type" => "index_not_found",
                                                    "message" => "index not found: no" } })])
    e = assert_raises(Kaus::IndexNotFound) { kaus.search("no") }
    assert_equal "index_not_found", e.type
    assert_equal 404, e.status
    assert_includes e.message, "index not found: no"
  end

  def test_version_conflict
    kaus, = client_with([answer(409, { "error" => { "type" => "version_conflict",
                                                    "message" => "conflict" } })])
    assert_raises(Kaus::VersionConflict) do
      kaus.index_document("posts", { "id" => "p1" }, if_version: 3)
    end
  end

  def test_a_non_json_error_body_still_becomes_a_typed_error
    kaus, = client_with([answer(502, "<html>bad gateway</html>")],
                        retry_policy: Kaus::RetryPolicy.new(retries: 0))
    e = assert_raises(Kaus::ServerError) { kaus.list_indices }
    assert_equal 502, e.status
    assert_equal "internal", e.type
  end

  def test_get_document_question_mark_returns_nil_and_reraises_anything_else
    kaus, = client_with([answer(404, { "error" => { "type" => "doc_not_found",
                                                    "message" => "no" } })])
    assert_nil kaus.get_document?("posts", "x")

    other, = client_with([answer(403, { "error" => { "type" => "forbidden", "message" => "no" } })])
    assert_raises(Kaus::Forbidden) { other.get_document?("posts", "x") }
  end

  def test_get_document_raises_rather_than_returning_found_false
    kaus, = client_with([answer(404, { "error" => { "type" => "doc_not_found",
                                                    "message" => "no" } })])
    assert_raises(Kaus::DocNotFound) { kaus.get_document("posts", "x") }
  end

  # ----------------------------------------------------------------- retry ---

  def test_a_read_is_retried_on_503
    kaus, rec = client_with([
                              answer(503, { "error" => { "type" => "internal",
                                                         "message" => "starting" } }),
                              answer(200, { "indices" => ["posts"] })
                            ])
    assert_equal ["posts"], kaus.list_indices
    assert_equal 2, rec.calls.length
  end

  def test_a_read_is_retried_on_a_connection_failure
    kaus, rec = client_with([Errno::ECONNRESET.new, answer(200, { "hits" => [] })])
    kaus.search("posts")
    assert_equal 2, rec.calls.length
  end

  def test_a_counter_bump_is_never_retried_even_on_a_connection_failure
    kaus, rec = client_with([Errno::ECONNRESET.new])
    assert_raises(Kaus::ConnectionFailed) { kaus.counters("posts", "p1", [Kaus.incr("likes")]) }
    assert_equal 1, rec.calls.length, "an incr that may have been applied must not be repeated"
  end

  def test_a_bulk_is_never_retried_on_503
    kaus, rec = client_with([answer(503, { "error" => { "type" => "internal",
                                                        "message" => "busy" } })])
    assert_raises(Kaus::ServerError) do
      kaus.bulk("posts", [{ "op" => "index", "doc" => { "id" => "a" } }])
    end
    assert_equal 1, rec.calls.length
  end

  def test_a_delete_is_retried_because_deleting_twice_is_the_same_state
    kaus, rec = client_with([
                              answer(503, { "error" => { "type" => "internal",
                                                         "message" => "busy" } }),
                              answer(200, { "result" => "deleted" })
                            ])
    kaus.delete_document("posts", "p1")
    assert_equal 2, rec.calls.length
  end

  def test_a_400_is_not_retried
    kaus, rec = client_with([answer(400, { "error" => { "type" => "bad_request",
                                                        "message" => "no" } })])
    assert_raises(Kaus::BadRequest) { kaus.list_indices }
    assert_equal 1, rec.calls.length
  end

  def test_retries_give_up_after_the_configured_count
    kaus, rec = client_with(
      [answer(500, { "error" => { "type" => "internal", "message" => "no" } })],
      retry_policy: Kaus::RetryPolicy.new(retries: 3, backoff: 0.001, max_backoff: 0.001)
    )
    assert_raises(Kaus::ServerError) { kaus.list_indices }
    assert_equal 4, rec.calls.length
  end

  def test_retry_after_on_429_is_read_into_the_error
    kaus, = client_with(
      [answer(429, { "error" => { "type" => "too_many_requests", "message" => "slow" } },
              { "retry-after" => ["1"] })],
      retry_policy: Kaus::RetryPolicy.new(retries: 0)
    )
    e = assert_raises(Kaus::TooManyRequests) { kaus.list_indices }
    assert_in_delta 1.0, e.retry_after
  end

  # ------------------------------------------------------------------ auth ---

  def test_api_key_credentials_become_a_base64_apikey_header
    kaus, rec = client_with([answer(200, { "indices" => [] })], api_key: %w[ingest s3cret])
    kaus.list_indices
    assert_equal "ApiKey #{Base64.strict_encode64("ingest:s3cret")}",
                 rec.calls[0]["authorization"]
  end

  def test_basic_credentials_become_a_base64_basic_header
    kaus, rec = client_with([answer(200, { "indices" => [] })], basic_auth: %w[ops pw])
    kaus.list_indices
    assert_equal "Basic #{Base64.strict_encode64("ops:pw")}", rec.calls[0]["authorization"]
  end

  # ------------------------------------------------------------------ scan ---

  def test_scan_follows_the_cursor
    kaus, rec = client_with([
                              answer(200, { "hits" => [{ "id" => "a" }], "cursor" => "c1" }),
                              answer(200, { "hits" => [{ "id" => "b" }], "cursor" => "c2" }),
                              answer(200, { "hits" => [] })
                            ])
    assert_equal(%w[a b], kaus.scan("posts", page_size: 1).map { |h| h["id"] })
    assert_equal "", JSON.parse(rec.calls[0].body)["cursor"]
    assert_equal "c1", JSON.parse(rec.calls[1].body)["cursor"]
  end

  def test_scan_without_a_block_returns_an_enumerator
    kaus, = client_with([answer(200, { "hits" => [{ "id" => "a" }] })])
    assert_kind_of Enumerator, kaus.scan("posts")
  end

  def test_not_leader_is_not_a_version_conflict
    # Both are 409s and they call for opposite recoveries. A version
    # conflict means somebody else's write landed and yours did not:
    # re-read and decide again. not_leader means no write landed at all,
    # anywhere, so the same write is correct to send to the current
    # leader -- and re-reading would show nothing new.
    mk = lambda do |status, type, message|
      Kaus::Errors.from_response(status: status, method: "POST", path: "/p",
                                 text: JSON.generate({ "error" => { "type" => type,
                                                                    "message" => message } }))
    end

    not_leader = mk.call(409, "not_leader", "no longer the leader. The write was NOT applied")
    assert_kind_of Kaus::NotLeader, not_leader
    refute_kind_of Kaus::VersionConflict, not_leader

    conflict = mk.call(409, "version_conflict", "version 3 != 4")
    assert_kind_of Kaus::VersionConflict, conflict
    refute_kind_of Kaus::NotLeader, conflict

    assert_kind_of Kaus::QueryNotFound, mk.call(404, "query_not_found", "no q")
  end
end
