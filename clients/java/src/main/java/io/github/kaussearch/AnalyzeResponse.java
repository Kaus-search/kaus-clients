package io.github.kaussearch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What {@code _analyze} returns: the tokens a field's analyzer produces for
 * some text. The way to find out why a query did not match.
 *
 * @param analyzer which analyzer ran
 * @param tokens what it produced
 */
public record AnalyzeResponse(String analyzer, List<Token> tokens) {

    /**
     * One token.
     *
     * @param token the term as indexed
     * @param startOffset where it starts in the input, in characters
     * @param endOffset where it ends
     * @param position its index in the token stream, which is what phrase
     *        queries compare
     */
    public record Token(String token, int startOffset, int endOffset, int position) {}

    static AnalyzeResponse from(Map<String, Object> m) {
        List<Token> tokens = new ArrayList<>();
        for (Object o : Json.asList(m.get("tokens"))) {
            Map<String, Object> t = Json.asMap(o);
            if (t == null) continue;
            tokens.add(new Token(
                    Json.asStringOrEmpty(t.get("token")),
                    Json.asInt(t.get("start_offset")),
                    Json.asInt(t.get("end_offset")),
                    Json.asInt(t.get("position"))));
        }
        return new AnalyzeResponse(Json.asStringOrEmpty(m.get("analyzer")), tokens);
    }

    /** Just the terms, in order. */
    public List<String> terms() {
        List<String> out = new ArrayList<>(tokens.size());
        for (Token t : tokens) out.add(t.token());
        return out;
    }
}
