package main

import (
	"crypto/ed25519"
	_ "embed"
	"encoding/base64"
	"encoding/json"
	"io"
	"os"
	"strings"
)

// Pinned to the same public key as the desktop updater. No keys or URLs
// from the downloaded document are used to verify it.
//
//go:embed payload/catalog-public-key.txt
var catalogKey string

const catalogLimit = 6_000_000

func verifyCatalog(input io.Reader, output io.Writer, trusted string) error {
	raw, err := io.ReadAll(io.LimitReader(input, catalogLimit+1))
	if err != nil || len(raw) > catalogLimit {
		return os.ErrInvalid
	}
	var envelope struct {
		Payload   string `json:"payload"`
		Signature string `json:"signature"`
	}
	if json.Unmarshal(raw, &envelope) != nil {
		return os.ErrInvalid
	}
	key, err := base64.StdEncoding.DecodeString(strings.TrimSpace(trusted))
	if err != nil || len(key) != ed25519.PublicKeySize {
		return os.ErrInvalid
	}
	signature, err := base64.StdEncoding.DecodeString(envelope.Signature)
	payload := []byte(envelope.Payload)
	if err != nil || !ed25519.Verify(key, payload, signature) {
		return os.ErrInvalid
	}
	// Older signed revisions only have desktop profiles. Return their
	// revision so they can be ignored without touching the offline copy.
	var catalog struct {
		Revision int64           `json:"revision"`
		Shared   json.RawMessage `json:"shared,omitempty"`
	}
	if json.Unmarshal(payload, &catalog) != nil || catalog.Revision <= 0 ||
		len(catalog.Shared) > 128*1024 {
		return os.ErrInvalid
	}
	return json.NewEncoder(output).Encode(catalog)
}
