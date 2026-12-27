package io.github.wagonse;

import java.util.Map;

/**
 * Turns an error response into the right {@link WagonException} subclass.
 *
 * <p>A body that is not the standard envelope — a proxy's HTML, an empty 502 —
 * still has to become a typed exception, so the status picks the class and
 * the raw text becomes the message.
 */
final class Errors {

    private Errors() {}

    static WagonException fromResponse(int status, String method, String path,
                                      String text, long retryAfterMillis) {
        String type = "";
        String message = text == null ? "" : text.strip();
        Object body = null;

        try {
            body = Json.decode(message);
            Map<String, Object> m = Json.asMap(body);
            if (m != null) {
                Map<String, Object> env = Json.asMap(m.get("error"));
                if (env != null) {
                    // The envelope is nested. Reading a top-level "type" and
                    // "reason" is the Elasticsearch shape and gives two empty
                    // strings here, which hides every error behind a bare
                    // "HTTP 400".
                    String t = Json.asString(env.get("type"));
                    if (t != null) type = t;
                    String msg = Json.asString(env.get("message"));
                    if (msg != null && !msg.isEmpty()) message = msg;
                }
            }
        } catch (DecodeException ignored) {
            body = null;
        }

        if (type.isEmpty()) type = fallbackType(status);
        if (message.isEmpty()) message = "HTTP " + status;

        return switch (type) {
            case "index_not_found" -> new IndexNotFoundException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "doc_not_found" -> new DocumentNotFoundException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "version_conflict" -> new VersionConflictException(
                    type, message, status, method, path, body, retryAfterMillis);
            // Without these two the fallback calls a 409 already_exists
            // and a 404 doc_not_found, which is wrong in both cases.
            case "not_leader" -> new NotLeaderException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "query_not_found" -> new QueryNotFoundException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "already_exists" -> new AlreadyExistsException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "bad_request", "schema", "expr", "query" -> new BadRequestException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "unauthenticated" -> new UnauthenticatedException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "forbidden" -> new ForbiddenException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "too_costly" -> new TooCostlyException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "too_many_requests" -> new TooManyRequestsException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "timeout" -> new ServerTimeoutException(
                    type, message, status, method, path, body, retryAfterMillis);
            case "storage", "internal" -> new ServerErrorException(
                    type, message, status, method, path, body, retryAfterMillis);
            // An unrecognised type still has to land somewhere useful, and
            // the status is the only other thing the server told us.
            default -> byStatus(type, message, status, method, path, body, retryAfterMillis);
        };
    }

    private static WagonException byStatus(String type, String message, int status,
                                          String method, String path, Object body,
                                          long retryAfterMillis) {
        if (status == 401) {
            return new UnauthenticatedException(type, message, status, method, path, body, retryAfterMillis);
        }
        if (status == 403) {
            return new ForbiddenException(type, message, status, method, path, body, retryAfterMillis);
        }
        if (status == 409) {
            return new AlreadyExistsException(type, message, status, method, path, body, retryAfterMillis);
        }
        if (status == 429) {
            return new TooManyRequestsException(type, message, status, method, path, body, retryAfterMillis);
        }
        if (status == 504) {
            return new ServerTimeoutException(type, message, status, method, path, body, retryAfterMillis);
        }
        if (status >= 500) {
            return new ServerErrorException(type, message, status, method, path, body, retryAfterMillis);
        }
        if (status == 404) {
            return new WagonException(type, message, status, method, path, body, retryAfterMillis);
        }
        return new BadRequestException(type, message, status, method, path, body, retryAfterMillis);
    }

    static String fallbackType(int status) {
        if (status == 401) return "unauthenticated";
        if (status == 403) return "forbidden";
        if (status == 404) return "not_found";
        if (status == 409) return "already_exists";
        if (status == 429) return "too_many_requests";
        if (status == 504) return "timeout";
        if (status >= 500) return "internal";
        return "bad_request";
    }

    /**
     * Reads {@code Retry-After} in its delay-seconds form, in milliseconds.
     * The HTTP-date form is not read: the server sends seconds, and a date
     * would need a clock comparison whose answer is worse than the backoff
     * we would otherwise use.
     */
    static long retryAfterMillis(String header) {
        if (header == null || header.isBlank()) return 0L;
        try {
            double secs = Double.parseDouble(header.trim());
            if (secs < 0 || Double.isNaN(secs) || Double.isInfinite(secs)) return 0L;
            return (long) (secs * 1000.0);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
