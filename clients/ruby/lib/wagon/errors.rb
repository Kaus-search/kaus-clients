# frozen_string_literal: true

module Wagon
  # Anything this client raises.
  class Error < StandardError; end

  # The server answered, and the answer was an error.
  #
  # Every failure the server reports arrives as
  # <tt>{"error": {"type": ..., "message": ...}}</tt>. The +type+ is stable --
  # the server documents it as the thing clients switch on -- so it is carried
  # through unchanged rather than re-derived from the status code.
  class APIError < Error
    # The server's +error.type+. Rescue on the class, or branch on this; never
    # on the message.
    attr_reader :type, :status, :method, :path, :body

    def initialize(type:, message:, status:, method:, path:, body: nil)
      @type = type
      @status = status
      @method = method
      @path = path
      @body = body
      super("#{status} #{type}: #{message} (#{method} #{path})")
    end
  end

  # No such index. +index_not_found+, 404.
  class IndexNotFound < APIError; end
  # No such document in the document store. +doc_not_found+, 404.
  class DocNotFound < APIError; end
  # +if_version+ did not match, or a create found a document. 409.
  class VersionConflict < APIError; end

  # This node is not the leader of that shard, so the write was not
  # applied -- here or anywhere. +not_leader+, 409.
  #
  # A 409 like VersionConflict, and the opposite situation. A version
  # conflict means somebody else's write landed and yours did not, so you
  # re-read and decide again. This means no write landed at all: the
  # record was discarded by every node. Sending the same write to the
  # current leader is correct and cannot apply it twice.
  class NotLeader < APIError; end

  # No such stored query. +query_not_found+, 404.
  class QueryNotFound < APIError; end
  # The index already exists with a different schema. 409.
  class AlreadyExists < APIError; end
  # The request itself is wrong. 400, including +schema+, +expr+ and +query+.
  class BadRequest < APIError; end
  # Missing or unusable credentials. 401.
  class Unauthenticated < APIError; end
  # Authenticated and not permitted. 403.
  class Forbidden < APIError; end

  # More than this server will spend on one request.
  #
  # 400 rather than 429: the same request will fail again, so ask for less
  # rather than waiting.
  class TooCostly < APIError; end

  # Rate limited. 429. +retry_after+ comes from the +Retry-After+ header.
  class TooManyRequests < APIError
    attr_reader :retry_after

    def initialize(retry_after: nil, **kwargs)
      @retry_after = retry_after
      super(**kwargs)
    end
  end

  # The server gave up on the request. 504.
  class ServerTimeout < APIError; end
  # The server broke. 500.
  class ServerError < APIError; end

  # The request never produced an HTTP answer.
  #
  # DNS, connect, reset, or a client-side deadline. Whether the server applied
  # it is unknown, which is why non-idempotent writes are not retried on this.
  class ConnectionFailed < Error
    attr_reader :method, :path

    def initialize(message, method, path)
      @method = method
      @path = path
      super("#{message} (#{method} #{path})")
    end
  end

  # Builds the right error from a response.
  module Errors
    BY_TYPE = {
      "index_not_found" => IndexNotFound,
      "doc_not_found" => DocNotFound,
      "version_conflict" => VersionConflict,
      # Without these two the status fallback calls a 409 AlreadyExists
      # and a 404 DocNotFound, which is wrong in both cases.
      "not_leader" => NotLeader,
      "query_not_found" => QueryNotFound,
      "already_exists" => AlreadyExists,
      "bad_request" => BadRequest,
      "schema" => BadRequest,
      "expr" => BadRequest,
      "query" => BadRequest,
      "unauthenticated" => Unauthenticated,
      "forbidden" => Forbidden,
      "too_costly" => TooCostly,
      "too_many_requests" => TooManyRequests,
      "timeout" => ServerTimeout,
      "storage" => ServerError,
      "internal" => ServerError
    }.freeze

    module_function

    # A body that is not the standard envelope -- a proxy's HTML, an empty 502
    # -- still has to become a typed error, so the status picks the class and
    # the raw text becomes the message.
    def from_response(status:, method:, path:, text:, retry_after: nil)
      type = nil
      message = text.to_s.strip
      body = nil
      begin
        body = JSON.parse(text)
        if body.is_a?(Hash) && body["error"].is_a?(Hash)
          type = body["error"]["type"]
          message = body["error"]["message"] || message
        end
      rescue JSON::ParserError
        # Not JSON. Keep the text.
      end

      type ||= fallback_type(status)
      message = "HTTP #{status}" if message.empty?

      klass = BY_TYPE.fetch(type, APIError)
      args = { type: type, message: message, status: status, method: method, path: path,
               body: body }
      return TooManyRequests.new(retry_after: retry_after, **args) if klass == TooManyRequests

      klass.new(**args)
    end

    def fallback_type(status)
      case status
      when 401 then "unauthenticated"
      when 403 then "forbidden"
      when 404 then "not_found"
      when 409 then "already_exists"
      when 429 then "too_many_requests"
      when 504 then "timeout"
      else status >= 500 ? "internal" : "bad_request"
      end
    end
  end
end
