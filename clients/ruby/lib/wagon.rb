# frozen_string_literal: true

require_relative "wagon/version"
require_relative "wagon/errors"
require_relative "wagon/connection_pool"
require_relative "wagon/transport"
require_relative "wagon/client"

# Client for the Wagon search engine.
#
#   Wagon::Client.open("http://localhost:8080") do |wagon|
#     wagon.counters("posts", "p1", [Wagon.incr("likes")])
#     wagon.search("posts", query: { type: "match_all" })
#   end
module Wagon
  module_function

  # A field definition.
  #
  # +extra+ carries the per-type options: +analyzer+, +search_as_you_type+ and
  # +positions+ for text, +lowercase+ for keyword.
  def field(name, type, fast: false, stored: true, indexed: true, multi: false, **extra)
    out = { "name" => name.to_s, "type" => type.to_s, "stored" => stored, "indexed" => indexed }
    out["fast"] = true if fast
    out["multi"] = true if multi
    extra.each { |k, v| out[k.to_s] = v }
    out
  end

  # A counter definition. +type+ is +i64+, +f64+ or +i64_set+.
  def counter(name, type = "i64", default: nil)
    out = { "name" => name.to_s, "type" => type.to_s }
    out["default"] = default unless default.nil?
    out
  end

  # Bump a counter. The hot path.
  def incr(name, by = 1)
    { "kind" => "incr", "name" => name.to_s, "by" => by }
  end

  # Set a counter outright.
  def set_counter(name, value)
    { "kind" => "set", "name" => name.to_s, "value" => value }
  end

  # Set a document field.
  def set_field(name, value)
    { "kind" => "set", "field" => name.to_s, "value" => value }
  end
end
