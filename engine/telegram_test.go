package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"sync"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"golang.org/x/net/websocket"
)

// Interoperability fixture for the public transport prefix. There is no
// Telegram session, auth key, client identifier or MTProto message here.
func testTransportHeader(marker byte) []byte {
	h := make([]byte, 64)
	for i := range h {
		h[i] = byte(i + 1)
	}
	for i := 56; i < 60; i++ {
		h[i] = marker
	}
	b, _ := aes.NewCipher(h[8:40])
	var wire [64]byte
	cipher.NewCTR(b, h[40:56]).XORKeyStream(wire[:], h)
	copy(h[56:], wire[56:])
	return h
}

func TestTelegramMarkerAndDestination(t *testing.T) {
	for ip, want := range map[string]string{
		"95.161.76.100":   "venus.web.telegram.org",
		"95.161.76.101":   "",
		"149.154.167.41":  "venus.web.telegram.org",
		"149.154.167.51":  "venus.web.telegram.org",
		"149.154.167.91":  "vesta.web.telegram.org",
		"149.154.167.92":  "vesta.web.telegram.org",
		"149.154.167.222": "venus-1.web.telegram.org",
		"149.154.167.223": "venus-1.web.telegram.org",
		"149.154.165.120": "vesta-1.web.telegram.org",
		"149.154.166.120": "vesta-1.web.telegram.org",
		"149.154.167.220": "",
		"149.154.167.224": "",
		"149.154.165.121": "",
		"149.154.167.40":  "",
		"149.154.167.99":  "",
		"149.154.175.50":  "",
		"91.108.56.113":   "",
		"192.0.2.1":       "",
	} {
		wantMedia := want == "venus-1.web.telegram.org" || want == "vesta-1.web.telegram.org"
		if telegramMediaHost(telegramEndpoint(ip)) != wantMedia {
			t.Fatalf("wrong media framing scope for %s", ip)
		}
		for _, tag := range []byte{0xef, 0xee, 0xdd} {
			p := testTransportHeader(tag)
			original := bytes.Clone(p)
			if got := telegramHost(p, ip); got != want || !bytes.Equal(original, p) {
				t.Fatalf("%s %x: %q, wanted %q", ip, tag, got, want)
			}
		}
		for _, p := range [][]byte{nil, make([]byte, 64), testTransportHeader(0xef)[:63], testTransportHeader(0), append(testTransportHeader(0xee), 1)} {
			if telegramHost(p, ip) != "" {
				t.Fatalf("unrecognized %d-byte stream to %s was routed to WS", len(p), ip)
			}
		}
	}
	if !isTelegramSite("t.me") || isTelegramSite("fake.telegram.org") || isTelegramSite("t.me.example.org") {
		t.Fatal("wrong web domain scope")
	}
}

type tgTestDialer struct {
	N.Dialer
	calls []string
	dial  func(context.Context, string) (net.Conn, error)
}

func (d *tgTestDialer) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	d.calls = append(d.calls, to.String())
	return d.dial(ctx, to.String())
}

func TestTelegramSiteFallback(t *testing.T) {
	const dest = "149.154.167.99:443"
	for _, tc := range []struct {
		dst  string
		err  error
		want []string
	}{
		{dest, nil, []string{dest}},
		{dest, io.EOF, []string{dest, telegramIngress}},
		{"149.154.167.99:80", io.EOF, []string{"149.154.167.99:80"}},
		{"192.0.2.1:443", io.EOF, []string{"192.0.2.1:443"}},
	} {
		dial := &tgTestDialer{dial: func(_ context.Context, _ string) (net.Conn, error) { return nil, tc.err }}
		d := &telegramSiteDialer{dial}
		_, _ = d.DialContext(t.Context(), "tcp", M.ParseSocksaddr(tc.dst))
		if !slices.Equal(dial.calls, tc.want) {
			t.Fatalf("%s routed to %v", tc.dst, dial.calls)
		}
	}
}

func TestTelegramUpgradeCancellationAndFallback(t *testing.T) {
	to := M.ParseSocksaddr("149.154.167.51:443")
	for _, cancelDuringSetup := range []bool{false, true} {
		ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
		done := make(chan struct{})
		dial := &tgTestDialer{dial: func(_ context.Context, addr string) (net.Conn, error) {
			if addr != telegramIngress {
				return nil, io.EOF
			}
			a, b := net.Pipe()
			go func() {
				defer close(done)
				defer b.Close()
				if cancelDuringSetup {
					var one [1]byte
					_, _ = b.Read(one[:])
					cancel()
					_, _ = io.Copy(io.Discard, b)
				}
			}()
			return a, nil
		}}
		d := &telegramDialer{Dialer: dial, host: telegramEndpoint(to.Addr.String())}
		_, err := d.DialContext(ctx, "tcp", to)
		cancel()
		if cancelDuringSetup {
			if !errors.Is(err, context.Canceled) || len(dial.calls) != 1 {
				t.Fatalf("retried on cancellation: %v, %v", err, dial.calls)
			}
		} else if !errors.Is(err, io.EOF) || !slices.Equal(dial.calls, []string{telegramIngress, to.String()}) {
			t.Fatalf("missing direct fallback: %v, %v", err, dial.calls)
		}
		select {
		case <-done:
		case <-time.After(time.Second):
			t.Fatal("setup socket left open")
		}
	}
}

func TestVerifiedTelegramStream(t *testing.T) {
	ws := websocket.Server{
		Handshake: func(cfg *websocket.Config, r *http.Request) error {
			if r.URL.Path != "/apiws" || r.TLS.ServerName != "example.com" || !slices.Equal(cfg.Protocol, []string{"binary"}) {
				return errors.New("invalid request")
			}
			return nil
		},
		Handler: func(c *websocket.Conn) {
			c.PayloadType = websocket.BinaryFrame
			_, _ = io.Copy(c, c)
		},
	}
	s := httptest.NewTLSServer(ws)
	defer s.Close()
	certs := x509.NewCertPool()
	certs.AddCert(s.Certificate())
	for _, name := range []string{"wrong.example.net", "example.com"} {
		ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
		cfg, err := websocket.NewConfig("wss://"+name+"/apiws", "https://web.telegram.org")
		if err != nil {
			t.Fatal(err)
		}
		cfg.Protocol = []string{"binary"}
		raw, err := net.DialTimeout("tcp", s.Listener.Addr().String(), time.Second)
		if err != nil {
			t.Fatal(err)
		}
		c, err := upgradeTelegram(ctx, raw, cfg, &tls.Config{ServerName: name, RootCAs: certs, MinVersion: tls.VersionTLS12})
		cancel()
		if name != "example.com" {
			var bad *tls.CertificateVerificationError
			if !errors.As(err, &bad) {
				t.Fatalf("unexpected certificate handling: %v", err)
			}
			continue
		}
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		if err = c.SetDeadline(time.Now().Add(15 * time.Second)); err != nil {
			t.Fatal(err)
		}
		roundTrip := func(message []byte) {
			t.Helper()
			if n, err := c.Write(message); err != nil || n != len(message) {
				t.Fatalf("write %d %v", n, err)
			}
			reply := make([]byte, len(message))
			if _, err := io.ReadFull(c, reply); err != nil || !bytes.Equal(reply, message) {
				t.Fatalf("corrupted byte stream %v", err)
			}
		}
		roundTrip(testTransportHeader(0xef))
		roundTrip(bytes.Repeat([]byte{0xac}, 41))
		roundTrip(bytes.Repeat([]byte{0, 255, 1}, 350))
		// 16 MiB over a real local TLS WebSocket. Make sure short requests
		// still round-trip after many large reads and writes.
		chunk := make([]byte, 32<<10)
		for i := 0; i < 512; i++ {
			chunk[0], chunk[1] = byte(i), byte(i>>8)
			roundTrip(chunk)
			if i%16 == 15 {
				roundTrip(bytes.Repeat([]byte{byte(i)}, 89))
			}
		}
	}
}

type tgRecorder struct {
	net.Conn
	frames  [][]byte
	short   bool
	shortAt int
}

func (w *tgRecorder) Write(p []byte) (int, error) {
	if w.short || len(w.frames)+1 == w.shortAt {
		return 1, nil
	}
	w.frames = append(w.frames, bytes.Clone(p))
	return len(p), nil
}

func TestTelegramMediaBatches(t *testing.T) {
	r := new(tgRecorder)
	c := &telegramStream{Conn: r, media: true}
	h := testTransportHeader(0xef)
	for _, size := range []int{3221, 0, 64, 81, 128, 129, 400, 2048, 2049, 4461, 15272, 32768, 65536} {
		p := make([]byte, size)
		for i := range p {
			p[i] = byte(i)
		}
		first := !c.started
		if first {
			p = append(bytes.Clone(h), p...)
		}
		r.frames = nil
		n, err := c.Write(p)
		if err != nil || n != len(p) || !bytes.Equal(p, bytes.Join(r.frames, nil)) {
			t.Fatalf("batch %d changed: wrote %d bytes, %v", size, n, err)
		}
		if first && !bytes.Equal(r.frames[0], h) {
			t.Fatal("preamble must occupy its own frame")
		}
		for _, frame := range r.frames {
			if len(frame) == 0 || (size <= 32768 && len(frame) > 128) {
				t.Fatalf("batch %d has a %d-byte frame", size, len(frame))
			}
		}
		if size > 32768 && len(r.frames) != 1 {
			t.Fatal("large upload was reframed")
		}
	}
	r.frames = nil
	r.shortAt = 3
	if n, err := c.Write(make([]byte, 4461)); n != 257 || !errors.Is(err, io.ErrShortWrite) {
		t.Fatalf("short write mid-batch: %d bytes, %v", n, err)
	}
}

func TestTelegramFramesAndConcurrentWrites(t *testing.T) {
	r := new(tgRecorder)
	c := &telegramStream{Conn: r}
	_, _ = c.Write(nil)
	h := testTransportHeader(0xee)
	_, _ = c.Write(h)
	var wg sync.WaitGroup
	for i := 1; i <= 16; i++ {
		wg.Go(func() { _, _ = c.Write(bytes.Repeat([]byte{byte(i)}, 400)) })
	}
	wg.Wait()
	if len(r.frames) != 33 || !bytes.Equal(r.frames[0], h) {
		t.Fatalf("unexpected frame count or boundary %d", len(r.frames))
	}
	for i := 1; i < len(r.frames); i += 2 {
		if len(r.frames[i]) != 128 || len(r.frames[i+1]) != 272 {
			t.Fatalf("changed framing at write %d", (i+1)/2)
		}
	}
	data := bytes.Join(r.frames[1:], nil)
	if len(data) != 16*400 {
		t.Fatalf("lost bytes: %d", len(data))
	}
	for len(data) > 0 {
		if !bytes.Equal(data[:400], bytes.Repeat(data[:1], 400)) {
			t.Fatal("interleaved writes")
		}
		data = data[400:]
	}
	for _, started := range []bool{false, true} {
		c := &telegramStream{Conn: &tgRecorder{short: true}, started: started}
		if n, err := c.Write(make([]byte, 400)); n != 1 || !errors.Is(err, io.ErrShortWrite) {
			t.Fatalf("short write: %d, %v", n, err)
		}
	}
}

func TestTelegramCombinedPreambleAndSustainedTransfer(t *testing.T) {
	r := new(tgRecorder)
	c := &telegramStream{Conn: r}
	h := testTransportHeader(0xef)
	start := append(bytes.Clone(h), bytes.Repeat([]byte{0x71}, 41)...)
	if n, err := c.Write(start); err != nil || n != len(start) || len(r.frames) != 2 || !bytes.Equal(r.frames[0], h) || !bytes.Equal(r.frames[1], start[64:]) {
		t.Fatal("coalesced preamble split or changed")
	}
	for i := 0; i < 32; i++ {
		for _, size := range []int{80, 81, 89, 2048, 2049, 32768} {
			original := bytes.Repeat([]byte{byte(i)}, size)
			r.frames = nil
			n, err := c.Write(original)
			count := 1
			if size > 80 && size <= 2048 {
				count = 2
			}
			if err != nil || n != size || len(r.frames) != count || !bytes.Equal(bytes.Join(r.frames, nil), original) {
				t.Fatalf("round %d size %d: %d bytes in %d frames (%v)", i, size, n, len(r.frames), err)
			}
		}
	}
}
