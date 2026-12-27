# frozen_string_literal: true

require_relative "test_helper"

class ClientTest < Minitest::Test
  # ---------------------------------------------------------------- routes ---

  def test_create_index_fills_the_name_from_the_path
    wagon, rec = client_with([answer(201, { "acknowledged" => true, "index" => "posts",
                                            "created" => true })])
    out = wagon.create_index("posts", fields: [Wagon.field(:id, :keyword, fast: true)])
    assert_equal "PUT", rec.calls[0].method
    assert_equal "/v1/indices/posts", rec.calls[0].path
    assert_equal "posts", JSON.parse(rec.calls[0].body)["name"]
    assert_equal true, out["created"]
  end

  def test_symbol_keys_are_sent_as_strings
    wagon, rec = client_with([answer(201, {})])
    wagon.create_index("posts", fields: [{ name: :title, type: :text }])
    body = JSON.parse(rec.calls[0].body)
    assert_equal({ "name" => "title", "type" => "text" }, body["fields"][0])
  end

  def test_index_document_sends_refresh_and_if_version
    wagon, rec = client_with([answer(201, {})])
    wagon.index_document("posts", { "id" => "p1" }, refresh: true, if_version: 0)
    assert_equal "/v1/indices/posts/_doc?refresh=true&if_version=0", rec.calls[0].path
  end

  def test_wait_for_is_spelled_the_way_the_server_parses_it
    wagon, rec = client_with([answer(200, {})])
    wagon.counters("posts", "p1", [Wagon.incr("likes")], refresh: :wait_for)
    assert_includes rec.calls[0].path, "refresh=wait_for"
    assert_equal({ "id" => "p1", "ops" => [{ "kind" => "incr", "name" => "likes", "by" => 1 }] },
                 JSON.parse(rec.calls[0].body))
  end

  def test_bulk_sends_ndjson_not_a_json_array
    wagon, rec = client_with([answer(200, { "took_ms" => 1, "errors" => false, "items" => [] })])
    wagon.bulk("posts", [
                 { "op" => "index", "doc" => { "id" => "a" } },
                 { "op" => "counters", "id" => "a", "ops" => [Wagon.incr("views", 2)] }
               ])
    assert_equal "application/x-ndjson", rec.calls[0]["content-type"]
    lines = rec.calls[0].body.strip.split("\n")
    assert_equal(%w[index counters], lines.map { |l| JSON.parse(l)["op"] })
  end

  def test_bulk_with_no_operations_is_a_client_side_error
    wagon, = client_with([answer(200, {})])
    assert_raises(ArgumentError) { wagon.bulk("posts", []) }
  end

  def test_search_fills_the_index_into_the_body
    wagon, rec = client_with([answer(200, { "hits" => [] })])
    wagon.search("posts", query: { type: "match_all" }, size: 2)
    body = JSON.parse(rec.calls[0].body)
    assert_equal "posts", body["index"]
    assert_equal({ "type" => "match_all" }, body["query"])
    assert_equal 2, body["size"]
  end

  def test_search_passes_routing_in_the_url
    wagon, rec = client_with([answer(200, { "hits" => [] })])
    wagon.search("posts", { query: { type: "match_all" } }, routing: "tenant-1")
    assert_includes rec.calls[0].path, "routing=tenant-1"
  end

  def test_path_segments_are_escaped
    wagon, rec = client_with([answer(200, {})])
    wagon.get_document("my index", "a/b")
    assert_equal "/v1/indices/my%20index/_doc/a%2Fb", rec.calls[0].path
  end

  def test_list_backups_asks_for_all_because_the_server_ignores_the_name
    wagon, rec = client_with([answer(200, { "snapshots" => [] })])
    wagon.list_backups("backups")
    assert_equal "/v1/_snapshot/backups/_all", rec.calls[0].path
  end

  # ---------------------------------------------------------------- errors ---

  def test_index_not_found_carries_type_and_status
    wagon, = client_with([answer(404, { "error" => { "type" => "index_not_found",
                                                     "message" => "index not found: no" } })])
    e = assert_raises(Wagon::IndexNotFound) { wagon.search("no") }
    assert_equal "index_not_found", e.type
    assert_equal 404, e.status
    assert_includes e.message, "index not found: no"
  end

  def test_version_conflict
    wagon, = client_with([answer(409, { "error" => { "type" => "version_conflict",
                                                     "message" => "conflict" } })])
    assert_raises(Wagon::VersionConflict) do
      wagon.index_document("posts", { "id" => "p1" }, if_version: 3)
    end
  end

  def test_a_non_json_error_body_still_becomes_a_typed_error
    wagon, = client_with([answer(502, "<html>bad gateway</html>")],
                         retry_policy: Wagon::RetryPolicy.new(retries: 0))
    e = assert_raises(Wagon::ServerError) { wagon.list_indices }
    assert_equal 502, e.status
    assert_equal "internal", e.type
  end

  def test_get_document_question_mark_returns_nil_and_reraises_anything_else
    wagon, = client_with([answer(404, { "error" => { "type" => "doc_not_found",
                                                     "message" => "no" } })])
    assert_nil wagon.get_document?("posts", "x")

    other, = client_with([answer(403, { "error" => { "type" => "forbidden", "message" => "no" } })])
    assert_raises(Wagon::Forbidden) { other.get_document?("posts", "x") }
  end

  def test_get_document_raises_rather_than_returning_found_false
    wagon, = client_with([answer(404, { "error" => { "type" => "doc_not_found",
                                                     "message" => "no" } })])
    assert_raises(Wagon::DocNotFound) { wagon.get_document("posts", "x") }
  end

  # ----------------------------------------------------------------- retry ---

  def test_a_read_is_retried_on_503
    wagon, rec = client_with([
                               answer(503, { "error" => { "type" => "internal",
                                                          "message" => "starting" } }),
                               answer(200, { "indices" => ["posts"] })
                             ])
    assert_equal ["posts"], wagon.list_indices
    assert_equal 2, rec.calls.length
  end

  def test_a_read_is_retried_on_a_connection_failure
    wagon, rec = client_with([Errno::ECONNRESET.new, answer(200, { "hits" => [] })])
    wagon.search("posts")
    assert_equal 2, rec.calls.length
  end

  def test_a_counter_bump_is_never_retried_even_on_a_connection_failure
    wagon, rec = client_with([Errno::ECONNRESET.new])
    assert_raises(Wagon::ConnectionFailed) { wagon.counters("posts", "p1", [Wagon.incr("likes")]) }
    assert_equal 1, rec.calls.length, "an incr that may have been applied must not be repeated"
  end

  def test_a_bulk_is_never_retried_on_503
    wagon, rec = client_with([answer(503, { "error" => { "type" => "internal",
                                                         "message" => "busy" } })])
    assert_raises(Wagon::ServerError) do
      wagon.bulk("posts", [{ "op" => "index", "doc" => { "id" => "a" } }])
    end
    assert_equal 1, rec.calls.length
  end

  def test_a_delete_is_retried_because_deleting_twice_is_the_same_state
    wagon, rec = client_with([
                               answer(503, { "error" => { "type" => "internal",
                                                          "message" => "busy" } }),
                               answer(200, { "result" => "deleted" })
                             ])
    wagon.delete_document("posts", "p1")
    assert_equal 2, rec.calls.length
  end

  def test_a_400_is_not_retried
    wagon, rec = client_with([answer(400, { "error" => { "type" => "bad_request",
                                                         "message" => "no" } })])
    assert_raises(Wagon::BadRequest) { wagon.list_indices }
    assert_equal 1, rec.calls.length
  end

  def test_retries_give_up_after_the_configured_count
    wagon, rec = client_with(
      [answer(500, { "error" => { "type" => "internal", "message" => "no" } })],
      retry_policy: Wagon::RetryPolicy.new(retries: 3, backoff: 0.001, max_backoff: 0.001)
    )
    assert_raises(Wagon::ServerError) { wagon.list_indices }
    assert_equal 4, rec.calls.length
  end

  def test_retry_after_on_429_is_read_into_the_error
    wagon, = client_with(
      [answer(429, { "error" => { "type" => "too_many_requests", "message" => "slow" } },
              { "retry-after" => ["1"] })],
      retry_policy: Wagon::RetryPolicy.new(retries: 0)
    )
    e = assert_raises(Wagon::TooManyRequests) { wagon.list_indices }
    assert_in_delta 1.0, e.retry_after
  end

  # ------------------------------------------------------------------ auth ---

  def test_api_key_credentials_become_a_base64_apikey_header
    wagon, rec = client_with([answer(200, { "indices" => [] })], api_key: %w[ingest s3cret])
    wagon.list_indices
    assert_equal "ApiKey #{Base64.strict_encode64("ingest:s3cret")}",
                 rec.calls[0]["authorization"]
  end

  def test_basic_credentials_become_a_base64_basic_header
    wagon, rec = client_with([answer(200, { "indices" => [] })], basic_auth: %w[ops pw])
    wagon.list_indices
    assert_equal "Basic #{Base64.strict_encode64("ops:pw")}", rec.calls[0]["authorization"]
  end

  # ------------------------------------------------------------------ scan ---

  def test_scan_follows_the_cursor
    wagon, rec = client_with([
                               answer(200, { "hits" => [{ "id" => "a" }], "cursor" => "c1" }),
                               answer(200, { "hits" => [{ "id" => "b" }], "cursor" => "c2" }),
                               answer(200, { "hits" => [] })
                             ])
    assert_equal(%w[a b], wagon.scan("posts", page_size: 1).map { |h| h["id"] })
    assert_equal "", JSON.parse(rec.calls[0].body)["cursor"]
    assert_equal "c1", JSON.parse(rec.calls[1].body)["cursor"]
  end

  def test_scan_without_a_block_returns_an_enumerator
    wagon, = client_with([answer(200, { "hits" => [{ "id" => "a" }] })])
    assert_kind_of Enumerator, wagon.scan("posts")
  end

  def test_not_leader_is_not_a_version_conflict
    # Both are 409s and they call for opposite recoveries. A version
    # conflict means somebody else's write landed and yours did not:
    # re-read and decide again. not_leader means no write landed at all,
    # anywhere, so the same write is correct to send to the current
    # leader -- and re-reading would show nothing new.
    mk = lambda do |status, type, message|
      Wagon::Errors.from_response(status: status, method: "POST", path: "/p",
                                  text: JSON.generate({ "error" => { "type" => type,
                                                                     "message" => message } }))
    end

    not_leader = mk.call(409, "not_leader", "no longer the leader. The write was NOT applied")
    assert_kind_of Wagon::NotLeader, not_leader
    refute_kind_of Wagon::VersionConflict, not_leader

    conflict = mk.call(409, "version_conflict", "version 3 != 4")
    assert_kind_of Wagon::VersionConflict, conflict
    refute_kind_of Wagon::NotLeader, conflict

    assert_kind_of Wagon::QueryNotFound, mk.call(404, "query_not_found", "no q")
  end
end
