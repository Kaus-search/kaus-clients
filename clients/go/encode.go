package wagon

import (
	"encoding/json"
	"fmt"
	"net/url"
)

func encodeJSON(v any) ([]byte, error) {
	b, err := json.Marshal(v)
	if err != nil {
		return nil, fmt.Errorf("wagon: encoding request body: %w", err)
	}
	return b, nil
}

// escape escapes one path segment. Index names, document ids, repository and
// snapshot names all come from callers, and a document id with a slash in it
// would otherwise change which route the server sees.
func escape(segment string) string {
	return url.PathEscape(segment)
}
