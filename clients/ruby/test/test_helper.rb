# frozen_string_literal: true

require "minitest/autorun"
require "json"
require "net/http"

require "wagon"

# Answers a canned list of responses, remembering every request.
#
# Passed to the client as `http:`, so no socket is opened and the pool is not
# created -- these tests are about what the client sends.
class Recorder
  attr_reader :calls

  def initialize(answers)
    @answers = answers
    @calls = []
  end

  def to_proc
    method(:call).to_proc
  end

  def call(request)
    @calls << request
    answer = @answers[[@calls.length - 1, @answers.length - 1].min]
    raise answer if answer.is_a?(Exception)

    status, body, headers = answer
    content = body.is_a?(String) ? body : JSON.generate(body)
    Response.new(status, content, headers || {})
  end

  # The slice of Net::HTTPResponse the transport uses.
  Response = Struct.new(:code_i, :body, :headers) do
    def code
      code_i.to_s
    end

    def to_hash
      headers
    end
  end
end

def answer(status, body, headers = nil)
  [status, body, headers]
end

def client_with(answers, **options)
  rec = Recorder.new(answers)
  options[:retry_policy] ||= Wagon::RetryPolicy.new(retries: 2, backoff: 0.001, max_backoff: 0.002)
  [Wagon::Client.new("http://wagon.invalid:8080", http: rec.to_proc, **options), rec]
end
