package main

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestSubscriptionFetch(t *testing.T) {
	plain := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { t.Error("downgrade reached HTTP") }))
	defer plain.Close()
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "GET" || r.UserAgent() != "V2DPI/1.0" || r.Referer() != "" {
			t.Error("unsafe headers or method")
		}
		switch r.URL.Path {
		case "/start":
			http.Redirect(w, r, "/list", 302)
		case "/list":
			io.WriteString(w, "list")
		case "/down":
			http.Redirect(w, r, plain.URL, 302)
		case "/loop":
			http.Redirect(w, r, "/loop", 302)
		case "/big":
			w.Header().Set("Content-Encoding", "gzip")
			z := gzip.NewWriter(w)
			z.Write(make([]byte, maxSubscriptionBytes+1))
			z.Close()
		default:
			http.Error(w, "secret", 403)
		}
	}))
	defer srv.Close()
	get := func(path string) ([]byte, error) {
		return downloadSubscription(context.Background(), srv.URL+path, srv.Client().Transport.(*http.Transport).Clone())
	}
	if b, err := get("/start?token=sensitive"); err != nil || string(b) != "list" {
		t.Fatalf("redirect: %q %v", b, err)
	}
	for _, path := range []string{"/down", "/loop"} {
		if _, err := get(path); !errors.Is(err, errSubscriptionRedirect) {
			t.Fatalf("redirect accepted: %s %v", path, err)
		}
	}
	if _, err := get("/big"); !errors.Is(err, errSubscriptionSize) {
		t.Fatalf("large gzip response: %v", err)
	}
	if b, err := get("/denied"); err == nil || b != nil {
		t.Fatal("provider error must not enter parser")
	}
}
func TestSubscriptionPipe(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/fail" {
			http.Error(w, "private", 403)
			return
		}
		fmt.Fprint(w, "list")
	}))
	defer srv.Close()
	for path, want := range map[string]string{"/start": "DATA 4\nlist", "/fail": "FAILED\n"} {
		input := strings.Replace(srv.URL, "127.0.0.1", "example.org", 1) + path + "?token=private\n127.0.0.1\n"
		s := bufio.NewScanner(strings.NewReader(input))
		s.Scan()
		var out bytes.Buffer
		if err := subscriptionCLI(s, &out); err != nil || out.String() != "RESOLVE example.org\n"+want {
			t.Errorf("wrong protocol: %q %v", out.String(), err)
		}
	}
}
