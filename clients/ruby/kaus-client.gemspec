# frozen_string_literal: true

require_relative "lib/kaus/version"

Gem::Specification.new do |spec|
  spec.name = "kaus-client"
  spec.version = Kaus::VERSION
  spec.summary = "Client for the Kaus search engine"
  spec.description = "Counters, expression ranking, collapse and the native /v1 API of Kaus, " \
                     "over a pooled keep-alive connection."
  spec.license = "Apache-2.0"
  spec.authors = ["Kaus contributors"]

  spec.homepage = "https://github.com/Kaus-search/kaus-clients"
  spec.metadata = {
    "homepage_uri" => spec.homepage,
    "source_code_uri" => "#{spec.homepage}/tree/main/clients/ruby",
    "bug_tracker_uri" => "#{spec.homepage}/issues",
    "rubygems_mfa_required" => "true"
  }

  spec.required_ruby_version = ">= 3.0"
  spec.files = Dir["lib/**/*.rb"] + ["README.md", "LICENSE"]
  spec.require_paths = ["lib"]

  # Only the standard library at runtime. json and net/http ship with Ruby but
  # are default gems, so they are declared.
  spec.add_dependency "base64", "~> 0.1"
  spec.add_dependency "json", "~> 2.0"
  spec.add_dependency "net-http", "~> 0.3"
end
