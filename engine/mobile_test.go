package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

// Split the client's first write at artificial TUN boundaries, including inside
// the TLS header. The server still has to complete a verified HTTPS exchange.
type splitWriter struct{ net.Conn }

func (w splitWriter) Write(b []byte) (int, error) {
	total := 0
	for len(b) > 0 {
		n, err := w.Conn.Write(b[:min(37, len(b))])
		total += n
		if err != nil {
			return total, err
		}
		if n == 0 {
			return total, io.ErrNoProgress
		}
		b = b[n:]
	}
	return total, nil
}

func TestVerifiedHTTPSOverPartialWrites(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.TLS == nil || r.TLS.ServerName != "example.com" || r.URL.Path != "/probe" {
			http.Error(w, "bad request", 400)
			return
		}
		io.WriteString(w, "verified")
	}))
	defer server.Close()
	roots := x509.NewCertPool()
	roots.AddCert(server.Certificate())
	for _, test := range []struct {
		name   string
		curves []tls.CurveID
	}{
		{"short", []tls.CurveID{tls.X25519}},
		{"default", nil},
	} {
		t.Run(test.name, func(t *testing.T) {
			transport := &http.Transport{
				DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
					c, err := new(net.Dialer).DialContext(ctx, network, addr)
					if err != nil {
						return nil, err
					}
					return splitWriter{&recordConn{Conn: c}}, nil
				},
				TLSClientConfig: &tls.Config{RootCAs: roots, ServerName: "example.com", CurvePreferences: test.curves},
			}
			defer transport.CloseIdleConnections()
			client := &http.Client{Transport: transport, Timeout: 5 * time.Second}
			for i := 0; i < 2; i++ {
				resp, err := client.Get(server.URL + "/probe")
				if err != nil {
					t.Fatal(err)
				}
				reply, err := io.ReadAll(resp.Body)
				resp.Body.Close()
				if err != nil || string(reply) != "verified" || resp.StatusCode != 200 {
					t.Fatalf("invalid response: %q, %v", reply, err)
				}
			}
		})
	}
}

type capture struct {
	net.Conn
	buf    bytes.Buffer
	closed bool
}

func (c *capture) Write(data []byte) (int, error) { return c.buf.Write(data) }
func (c *capture) Close() error                   { c.closed = true; return nil }
func (c *capture) CloseWrite() error              { c.closed = true; return nil }
func (c *capture) Read([]byte) (int, error)       { return 0, io.EOF }

func TestPreserveFirstRecordAndTail(t *testing.T) {
	c := &capture{}
	_ = tls.Client(c, &tls.Config{ServerName: "youtubei.googleapis.com", CurvePreferences: []tls.CurveID{tls.X25519}}).Handshake()
	hello := c.buf.Bytes()
	if len(hello) < 6 || int(binary.BigEndian.Uint16(hello[3:5])) != len(hello)-5 {
		t.Fatal("expected a single client record")
	}
	for i := 1; i < len(hello); i++ {
		if _, _, more := frameHello(hello[:i]); !more {
			t.Fatalf("prefix %d was treated as complete", i)
		}
	}
	tail := []byte{20, 3, 3, 0, 1, 1}
	wire, pace, more := frameHello(append(bytes.Clone(hello), tail...))
	if pace != short || more || !bytes.HasSuffix(wire, tail) {
		t.Fatal("data after ClientHello was lost")
	}
	var payload []byte
	records := 0
	for data := wire[:len(wire)-len(tail)]; len(data) > 0; records++ {
		if len(data) < 5 || !bytes.Equal(data[:3], hello[:3]) {
			t.Fatal("unexpected header")
		}
		n := int(binary.BigEndian.Uint16(data[3:5]))
		if n == 0 || n > len(data)-5 {
			t.Fatal("invalid record length")
		}
		payload = append(payload, data[5:5+n]...)
		data = data[5+n:]
	}
	if records != 3 || !bytes.Equal(payload, hello[5:]) {
		t.Fatal("handshake payload was changed")
	}
}

func TestNonHelloAndHalfClose(t *testing.T) {
	for _, b := range [][]byte{[]byte("GET / HTTP/1.1"), {23, 3, 3, 0, 1, 0}, {22, 3, 3, 255, 255, 1}, {22, 3, 3, 0, 1, 1}, {22, 3, 1, 0, 50, 2}} {
		actual, pace, more := frameHello(b)
		if pace != regular || more || !bytes.Equal(actual, b) {
			t.Fatal("non-hello modified")
		}
	}
	out := &capture{}
	c := &recordConn{Conn: out}
	prefix := []byte{22, 3, 1, 0}
	n, err := c.Write(prefix)
	if n != 4 || err != nil || out.buf.Len() != 0 {
		t.Fatal("invalid buffering")
	}
	if err = c.CloseWrite(); err != nil || !out.closed || !bytes.Equal(out.buf.Bytes(), prefix) {
		t.Fatal("half close lost data")
	}
}

type shortWriter struct{}

func (shortWriter) Write(b []byte) (int, error) { return len(b) - 1, nil }
func TestShortWrite(t *testing.T) {
	if !errors.Is(send(shortWriter{}, []byte("test")), io.ErrShortWrite) {
		t.Fatal("short write was ignored")
	}
}

func TestSessionTotals(t *testing.T) {
	var m meter
	m.CountForward(33)
	m.CountReverse(78)
	m.count(nil)
	if m.line() != "STATS 78 33 0 0 0 0 0" {
		t.Fatal(m.line())
	}
	if new(meter).line() != "STATS 0 0 0 0 0 0 0" {
		t.Fatal("state persisted across sessions")
	}
}
