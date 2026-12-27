# frozen_string_literal: true

require "net/http"
require "uri"

module Wagon
  # A small pool of started Net::HTTP connections.
  #
  # Net::HTTP keeps a connection alive across requests once +start+ has been
  # called, but it is not thread-safe, so sharing one across threads corrupts
  # responses. The pool hands a connection to one thread at a time and takes it
  # back afterwards, which is what makes keep-alive usable from a web app.
  #
  # Bounded and blocking: past +size+ checkouts a thread waits rather than
  # opening an unbounded number of sockets at the one moment the server is
  # already struggling.
  class ConnectionPool
    # Raised when no connection became free within the checkout timeout.
    class Timeout < Error; end

    attr_reader :size

    def initialize(uri:, size: 8, open_timeout: 5.0, read_timeout: 30.0, checkout_timeout: 5.0)
      @uri = uri
      @size = size
      @open_timeout = open_timeout
      @read_timeout = read_timeout
      @checkout_timeout = checkout_timeout

      @mutex = Mutex.new
      @resource = ConditionVariable.new
      @available = []
      @created = 0
      @closed = false
    end

    # Check a connection out, yield it, and put it back.
    #
    # A connection that raised is discarded rather than returned: a socket that
    # broke mid-response has unread bytes on it, and the next caller would read
    # them as its own answer.
    def with
      conn = checkout
      begin
        result = yield conn
      rescue StandardError
        discard(conn)
        raise
      end
      checkin(conn)
      result
    end

    def close
      @mutex.synchronize do
        @closed = true
        @available.each { |c| c.finish if c.started? }
        @available.clear
        @created = 0
      end
    end

    def closed?
      @mutex.synchronize { @closed }
    end

    private

    def checkout
      deadline = now + @checkout_timeout
      @mutex.synchronize do
        loop do
          raise Error, "client is closed" if @closed

          conn = @available.pop
          return conn if conn

          if @created < @size
            @created += 1
            return build
          end

          remaining = deadline - now
          raise Timeout, "no connection free within #{@checkout_timeout}s" if remaining <= 0

          @resource.wait(@mutex, remaining)
        end
      end
    end

    def checkin(conn)
      @mutex.synchronize do
        if @closed
          conn.finish if conn.started?
          @created -= 1
        else
          @available.push(conn)
        end
        @resource.signal
      end
    end

    def discard(conn)
      begin
        conn.finish if conn.started?
      rescue IOError, SystemCallError
        # Already gone.
      end
      @mutex.synchronize do
        @created -= 1
        @resource.signal
      end
    end

    def build
      http = Net::HTTP.new(@uri.host, @uri.port)
      http.use_ssl = @uri.scheme == "https"
      http.open_timeout = @open_timeout
      http.read_timeout = @read_timeout
      http.write_timeout = @read_timeout if http.respond_to?(:write_timeout=)
      # The whole point: one TCP connection, reused.
      http.keep_alive_timeout = 30
      http.start
      http
    end

    def now
      Process.clock_gettime(Process::CLOCK_MONOTONIC)
    end
  end
end
