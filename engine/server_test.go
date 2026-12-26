package main

import (
	"bytes"
	"context"
	"errors"
	"testing"
)

func TestServerSignalOnlyReportsStateChanges(t *testing.T) {
	var out bytes.Buffer
	s := new(serverSignal)
	bad := errors.New("details must stay in the engine")
	s.result(bad)
	s.start(&out)
	s.result(bad)
	s.result(context.Canceled)
	s.result(nil)
	s.result(nil)
	s.result(context.Canceled)
	if out.String() != "SERVER_FAILED\nSERVER_RECOVERED\n" {
		t.Fatalf("bad event sequence: %q", out.String())
	}
}
