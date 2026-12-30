package main

import (
	"bytes"
	"context"
	"errors"
	"net"
	"os"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

const mediaOrigin = "rr1---sn-gvnuxaxjvh-3gg6.googlevideo.com"

func TestMediaSpareScope(t *testing.T) {
	for _, pair := range [][2]string{
		{mediaOrigin, "rr2---sn-gvnuxaxjvh-3gg6.googlevideo.com"},
		{"rr5---sn-gvnuxaxjvh-3ggz.googlevideo.com", "rr6---sn-gvnuxaxjvh-3ggz.googlevideo.com"},
	} {
		if mediaSpare(pair[0]) != pair[1] || mediaSpare(pair[1]) != "" {
			t.Fatal("wrong fallback direction", pair)
		}
	}
	for _, invalid := range [][]string{{mediaOrigin, mediaOrigin}, {""}, {"rr1---sn-hxb54vo-3gg6.googlevideo.com"}, {mediaOrigin + ".org"}} {
		if _, err := newMobile(t.Context(), nil, nil, "dpi", mobileOptions{YouTubeFallback: invalid}); !errors.Is(err, os.ErrInvalid) {
			t.Fatal("unexpected fallback options", invalid, err)
		}
	}
	to := M.ParseSocksaddr("192.0.2.1:443")
	m := mobile{spares: map[string]string{mediaOrigin: mediaSpare(mediaOrigin)}}
	if m.spareFor(t.Context(), "tcp", to) != "" {
		t.Fatal("missing TLS metadata")
	}
	for _, tc := range []struct {
		name, proto, transport, addr string
		allowed                      bool
	}{
		{strings.ToUpper(mediaOrigin) + ".", "tls", "tcp", to.String(), true},
		{mediaOrigin, "tls", "tcp", "192.0.2.1:8443", false},
		{mediaOrigin, "tls", "udp", to.String(), false},
		{mediaOrigin, "http", "tcp", to.String(), false},
		{mediaOrigin, "tls", "tcp", "127.0.0.1:443", false},
		{mediaOrigin, "tls", "tcp", "10.0.0.1:443", false},
		{mediaOrigin, "tls", "tcp", "example.org:443", false},
		{mediaSpare(mediaOrigin), "tls", "tcp", to.String(), false},
		{"rr5---sn-gvnuxaxjvh-3ggz.googlevideo.com", "tls", "tcp", to.String(), false},
		{"a." + mediaOrigin, "tls", "tcp", to.String(), false},
	} {
		ctx := adapter.WithContext(t.Context(), &adapter.InboundContext{Domain: tc.name, Protocol: tc.proto})
		if got := m.spareFor(ctx, tc.transport, M.ParseSocksaddr(tc.addr)); (got != "") != tc.allowed {
			t.Fatal(tc, got)
		}
	}
}

type mediaDialStub struct {
	adapter.Outbound
	dial func(context.Context, string, M.Socksaddr) (net.Conn, error)
}

func (d mediaDialStub) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	return d.dial(ctx, network, to)
}

func TestMediaSpareBeforeFirstByte(t *testing.T) {
	// All times are synthetic. Even the losing dial may return a live
	// connection after cancellation, which must be closed without writing.
	for _, tc := range []struct {
		name                                  string
		primaryMs, spareMs                    int
		failPrimary, failSpare                bool
		cancelMs, wantMs, wantSpareMs, winner int
	}{
		{"fast", 100, 0, false, false, 0, 100, -1, 0},
		{"stalled", 5000, 350, false, false, 0, 1550, 1200, 1},
		{"primary recovers", 1290, 200, false, false, 0, 1290, 1200, 0},
		{"immediate error", 100, 350, true, false, 0, 450, 100, 1},
		{"spare fails", 1490, 100, false, true, 0, 1490, 1200, 0},
		{"both fail", 1450, 100, true, true, 0, 1450, 1200, -1},
		{"cancel one", 5000, 200, false, false, 250, 250, -1, -1},
		{"cancel both", 5000, 1500, false, false, 1700, 1700, 1200, -1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				firstErr := errors.New("primary")
				start := time.Now()
				to := M.ParseSocksaddr("192.0.2.1:443")
				conns := [2]capture{}
				calls := [2]int{-1, -1}
				dial := mediaDialStub{dial: func(ctx context.Context, network string, dest M.Socksaddr) (net.Conn, error) {
					index, wait, fail, reason := 0, tc.primaryMs, tc.failPrimary, firstErr
					if dest != to {
						if dest.Fqdn != mediaSpare(mediaOrigin) || dest.Port != 443 {
							t.Errorf("wrong target %v", dest)
						}
						index, wait, fail, reason = 1, tc.spareMs, tc.failSpare, errors.New("secondary")
					}
					if network != "tcp" || calls[index] != -1 {
						t.Error("wrong protocol or duplicate dial")
					}
					calls[index] = int(time.Since(start).Milliseconds())
					select {
					case <-time.After(time.Duration(wait) * time.Millisecond):
						if fail {
							return nil, reason
						}
					case <-ctx.Done():
					}
					return &conns[index], nil
				}}
				m := mobile{Outbound: dial, spares: map[string]string{mediaOrigin: mediaSpare(mediaOrigin)}}
				ctx, cancel := context.WithCancel(adapter.WithContext(t.Context(), &adapter.InboundContext{Domain: mediaOrigin, Protocol: "tls"}))
				defer cancel()
				if tc.cancelMs > 0 {
					time.AfterFunc(time.Duration(tc.cancelMs)*time.Millisecond, cancel)
				}
				c, err := m.DialContext(ctx, "tcp", to)
				synctest.Wait()
				if got := time.Since(start).Milliseconds(); int(got) != tc.wantMs || calls != [2]int{0, tc.wantSpareMs} {
					t.Fatalf("elapsed %d ms, calls %v", got, calls)
				}
				if tc.winner < 0 {
					want := firstErr
					if tc.cancelMs > 0 {
						want = context.Canceled
					}
					if c != nil || !errors.Is(err, want) {
						t.Fatalf("wrong error %v / %v", err, c)
					}
				} else {
					if err != nil {
						t.Fatal(err)
					}
					defer c.Close()
					hello := firstHello(t, mediaOrigin, false)
					want, _, _ := frameHello(hello)
					if _, err := c.Write(hello); err != nil || !bytes.Equal(conns[tc.winner].buf.Bytes(), want) || conns[tc.winner].closed {
						t.Fatal("winner lost the original TLS hello", err)
					}
				}
				for i := range conns {
					if i == tc.winner || calls[i] < 0 {
						continue
					}
					failed := i == 0 && tc.failPrimary || i == 1 && tc.failSpare
					if conns[i].buf.Len() != 0 || !failed && !conns[i].closed {
						t.Errorf("loser %d got data or leaked", i)
					}
				}
			})
		})
	}
}
