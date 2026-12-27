# frozen_string_literal: true

require "base64"
require "json"
require "net/http"
require "uri"

require_relative "connection_pool"
require_relative "errors"

module Wagon
  # How a safe-to-repeat request is retried.
  #
  # Backoff is exponential with full jitter: a fleet that failed together must
  # not retry together. A +Retry-After+ header on a 429 is honoured exactly.
  class RetryPolicy
    # @param retries [Integer] extra attempts after the first. 0 disables it.
    # @param backoff [Float] first backoff in seconds, doubling each attempt.
    # @param max_backoff [Float] ceiling for one backoff.
    def initialize(retries: 2, backoff: 0.1, max_backoff: 2.0)
      @retries = retries
      @backoff = backoff
      @max_backoff = max_backoff
    end

    attr_reader :retries, :backoff, :max_backoff

    def sleep_for(attempt, last)
      return last.retry_after if last.is_a?(TooManyRequests) && last.retry_after

      ceiling = [@backoff * (2**(attempt - 1)), @max_backoff].min
      rand * ceiling
    end
  end

  # The HTTP layer: a pooled keep-alive connection, and the retry rule.
  class Transport
    RETRYABLE_STATUS = [429, 500, 502, 503, 504].freeze

    attr_reader :base_uri

    # @param url [String] base URL of a Wagon node
    # @param api_key [Array(String, String), nil] +[id, secret]+
    # @param basic_auth [Array(String, String), nil] +[username, password]+
    # @param authorization [String, nil] an +Authorization+ header you built
    # @param pool_size [Integer] connections kept to this node
    # @param http [#request] swap the wire for tests; takes a Net::HTTP request
    def initialize(url,
                   api_key: nil,
                   basic_auth: nil,
                   authorization: nil,
                   pool_size: 8,
                   open_timeout: 5.0,
                   read_timeout: 30.0,
                   checkout_timeout: 5.0,
                   retry_policy: RetryPolicy.new,
                   headers: {},
                   http: nil)
      @base_uri = URI.parse(url)
      unless %w[http https].include?(@base_uri.scheme)
        raise ArgumentError, "url must be http or https, got #{@base_uri.scheme.inspect}"
      end

      @prefix = @base_uri.path.to_s.sub(%r{/\z}, "")
      @retry_policy = retry_policy
      @stub = http
      @headers = {
        "accept" => "application/json",
        "user-agent" => "wagon-client-ruby"
      }.merge(headers.transform_keys(&:downcase))

      auth = authorization
      auth ||= "ApiKey #{Base64.strict_encode64(api_key.join(":"))}" if api_key
      auth ||= "Basic #{Base64.strict_encode64(basic_auth.join(":"))}" if basic_auth
      @headers["authorization"] = auth if auth

      @pool =
        if @stub
          nil
        else
          ConnectionPool.new(
            uri: @base_uri,
            size: pool_size,
            open_timeout: open_timeout,
            read_timeout: read_timeout,
            checkout_timeout: checkout_timeout
          )
        end
    end

    def close
      @pool&.close
    end

    # Run a request and parse its body as JSON.
    #
    # @param idempotent [Boolean] whether repeating this is harmless. The
    #   client never guesses; every caller says.
    def json(method:, path:, idempotent:, params: nil, body: nil, raw_body: nil)
      text = text(method: method, path: path, params: params, body: body,
                  raw_body: raw_body, idempotent: idempotent)
      text.empty? ? nil : JSON.parse(text)
    end

    def text(method:, path:, idempotent:, params: nil, body: nil, raw_body: nil)
      full_path = @prefix + path + query_string(params)
      attempts = idempotent ? @retry_policy.retries + 1 : 1
      last = nil

      attempts.times do |attempt|
        sleep(@retry_policy.sleep_for(attempt, last)) if attempt.positive?

        begin
          status, response_headers, text = send_once(method, full_path, body, raw_body)
        rescue StandardError => e
          raise if e.is_a?(Error) && !e.is_a?(ConnectionPool::Timeout)

          last = ConnectionFailed.new(e.message, method, full_path)
          next if attempt + 1 < attempts

          raise last
        end

        return text if status >= 200 && status < 300

        error = Errors.from_response(
          status: status, method: method, path: full_path, text: text,
          retry_after: retry_after(response_headers)
        )
        raise error unless attempt + 1 < attempts && RETRYABLE_STATUS.include?(status)

        last = error
      end

      raise last
    end

    private

    def send_once(method, full_path, body, raw_body)
      request = build_request(method, full_path, body, raw_body)
      response = if @stub
                   @stub.call(request)
                 else
                   @pool.with { |http| http.request(request) }
                 end
      [response.code.to_i, response.to_hash, response.body.to_s]
    end

    def build_request(method, full_path, body, raw_body)
      klass = case method.to_s.upcase
              when "GET" then Net::HTTP::Get
              when "POST" then Net::HTTP::Post
              when "PUT" then Net::HTTP::Put
              when "DELETE" then Net::HTTP::Delete
              when "HEAD" then Net::HTTP::Head
              else raise ArgumentError, "unsupported method #{method}"
              end
      request = klass.new(full_path)
      @headers.each { |k, v| request[k] = v }
      if raw_body
        request.body = raw_body[0]
        request["content-type"] = raw_body[1]
      elsif !body.nil?
        request.body = JSON.generate(body)
        request["content-type"] = "application/json"
      end
      request
    end

    def query_string(params)
      return "" if params.nil? || params.empty?

      pairs = params.compact.map do |key, value|
        "#{URI.encode_www_form_component(key.to_s)}=#{URI.encode_www_form_component(value.to_s)}"
      end
      pairs.empty? ? "" : "?#{pairs.join("&")}"
    end

    def retry_after(headers)
      raw = headers && (headers["retry-after"] || headers["Retry-After"])
      raw = raw.first if raw.is_a?(Array)
      return nil unless raw

      Float(raw)
    rescue ArgumentError, TypeError
      nil
    end
  end
end
