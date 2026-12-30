package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"testing"
	"testing/synctest"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

type mediaPackets struct {
	net.Conn
	writes [][]byte
	closed bool
	fail   bool
}

func (p *mediaPackets) Write(data []byte) (int, error) {
	if p.fail {
		return 0, io.ErrClosedPipe
	}
	p.writes = append(p.writes, bytes.Clone(data))
	return len(data), nil
}
func (p *mediaPackets) Close() error {
	p.closed = true
	return nil
}

func TestMediaQUICScope(t *testing.T) {
	const name = "rr3---sn-8ph2xajvh-3ggl.googlevideo.com"
	const address = "128.75.235.206:443"
	for _, tc := range []struct {
		host, addr, proto string
		enabled, prepare  bool
	}{
		{name, address, "quic", true, true},
		{"rr5---sn-8ph2xajvh-3ggl.googlevideo.com", "128.75.235.208:443", "quic", true, true},
		{"rr6---sn-8ph2xajvh-3ggl.googlevideo.com", "128.75.235.209:443", "quic", true, true},
		{"rr2---sn-8ph2xajvh-3ggs.googlevideo.com", "89.113.122.109:443", "quic", true, true},
		{"r7---sn-ug5onuxaxjvh-n8v6.googlevideo.com", "188.43.61.146:443", "quic", true, true},
		{"rr7---sn-ug5onuxaxjvh-n8v6.googlevideo.com", "188.43.61.146:443", "quic", true, true},
		{"rr6---sn-ug5onuxaxjvh-n8v6.googlevideo.com", "188.43.61.146:443", "quic", true, false},
		{name, address, "quic", false, false},
		{name, address, "tls", true, false},
		{name + ".example.org", address, "quic", true, false},
		{name, "128.75.235.208:443", "quic", true, false},
		{name, "128.75.235.206:444", "quic", true, false},
		{name, "192.0.2.1:443", "quic", true, false},
		{name, name + ":443", "quic", true, false},
		{"", address, "quic", true, false},
	} {
		synctest.Test(t, func(t *testing.T) {
			ctx := adapter.WithContext(context.Background(), &adapter.InboundContext{Domain: tc.host, Protocol: tc.proto})
			to := M.ParseSocksaddr(tc.addr)
			sink := new(mediaPackets)
			m := &mobile{youtubeQUIC: tc.enabled, Outbound: mediaDialStub{dial: func(_ context.Context, network string, endpoint M.Socksaddr) (net.Conn, error) {
				if network != "udp" || endpoint != to {
					t.Fatalf("destination changed")
				}
				return sink, nil
			}}}
			before := time.Now()
			c, err := m.DialContext(ctx, "udp", to)
			if err != nil || c != sink || sink.closed {
				t.Fatalf("dial: %v", err)
			}
			want := 0
			if tc.prepare {
				want = 6
			}
			if len(sink.writes) != want || (tc.prepare && time.Since(before) != 8*time.Millisecond) {
				t.Fatalf("%+v, got %d", tc, len(sink.writes))
			}
			for _, b := range sink.writes {
				if !bytes.Equal(b, quicInitial) || len(b) != 1200 {
					t.Fatal("wrong datagram")
				}
			}
			for i := range 2 {
				data := []byte{1, 2, byte(i)}
				if _, err := c.Write(data); err != nil || len(sink.writes) != want+i+1 || !bytes.Equal(sink.writes[want+i], data) {
					t.Fatal("client payload changed")
				}
			}
		})
	}
}

func TestMediaQUICPreparationFailure(t *testing.T) {
	ctx := adapter.WithContext(t.Context(), &adapter.InboundContext{Domain: "rr3---sn-8ph2xajvh-3ggl.googlevideo.com", Protocol: "quic"})
	sink := &mediaPackets{fail: true}
	m := &mobile{youtubeQUIC: true, Outbound: mediaDialStub{dial: func(context.Context, string, M.Socksaddr) (net.Conn, error) { return sink, nil }}}
	c, err := m.DialContext(ctx, "udp", M.ParseSocksaddr("128.75.235.206:443"))
	if c != nil || !errors.Is(err, io.ErrClosedPipe) || !sink.closed {
		t.Fatal("failed socket must be closed")
	}
	err = prepareQUIC(ctx, func([]byte) (int, error) { return 1, nil })
	if !errors.Is(err, io.ErrShortWrite) {
		t.Fatal("expected short write error")
	}
}
