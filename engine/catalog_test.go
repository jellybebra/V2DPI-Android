package main

import (
	"bytes"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
)

func TestCatalogSignature(t *testing.T) {
	b64 := base64.StdEncoding.EncodeToString
	public, private, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	const current = `{"profiles":[{"document":"desktop"}],"shared":{"schema":1},"revision":74}`
	sign := func(payload string) string { return b64(ed25519.Sign(private, []byte(payload))) }
	for _, tt := range []struct {
		name, message, want string
	}{
		{"current", current, `{"revision":74,"shared":{"schema":1}}`},
		{"legacy", `{"revision":33,"profiles":[]}`, `{"revision":33}`},
		{"no revision", `{"shared":{}}`, ""},
		{"negative", `{"revision":-3}`, ""},
		{"too big", `{"revision":74,"shared":{"x":"` + strings.Repeat("x", 128*1024) + `"}}`, ""},
		{"too long", `{"revision":74,"padding":"` + strings.Repeat("a", catalogLimit) + `"}`, ""},
	} {
		t.Run(tt.name, func(t *testing.T) {
			raw, _ := json.Marshal(map[string]string{"payload": tt.message, "signature": sign(tt.message)})
			var out bytes.Buffer
			err := verifyCatalog(bytes.NewReader(raw), &out, b64(public))
			if (err != nil) != (tt.want == "") || strings.TrimSpace(out.String()) != tt.want {
				t.Fatalf("unexpected verification result %v, %d bytes", err, out.Len())
			}
		})
	}
	for _, tt := range []struct{ key, message, signature string }{
		{catalogKey, current, sign(current)},
		{"", current, sign(current)},
		{b64(public), current + " ", sign(current)},
		{b64(public), current, "invalid"},
	} {
		raw, _ := json.Marshal(map[string]string{"payload": tt.message, "signature": tt.signature})
		var out bytes.Buffer
		if verifyCatalog(bytes.NewReader(raw), &out, tt.key) == nil || out.Len() != 0 {
			t.Fatal("returned data from an unverified envelope")
		}
	}
}
