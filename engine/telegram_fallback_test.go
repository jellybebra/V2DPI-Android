package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"os"
	"slices"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

func TestTelegramFallbackScope(t *testing.T) {
	for _, tt := range []struct {
		dest    string
		network string
		want    bool
	}{
		{"149.154.175.53:443", "tcp", true},
		{"149.154.175.56:80", "tcp", true},
		{"149.154.175.56:5222", "tcp", true},
		{"149.154.175.56:443", "udp", false},
		{"149.154.175.56:5223", "tcp", false},
		{"149.154.175.54:443", "tcp", false},
		{"91.108.56.112:443", "tcp", false},
		{"91.108.56.114:5222", "tcp", false},
		{"91.108.56.113:80", "tcp", false},
		{"91.108.56.113:443", "udp", false},
		{"149.154.167.41:443", "tcp", false}, // no validated WS preamble
		{telegramIngress, "tcp", false},
		{"149.154.167.99:443", "tcp", false},
		{"telegram.org:443", "tcp", false},
		{"192.0.2.1:443", "tcp", false},
	} {
		for _, tag := range []string{"warp", "vless"} {
			direct := &tgTestDialer{dial: func(ctx context.Context, _ string) (net.Conn, error) {
				deadline, limited := ctx.Deadline()
				if limited != tt.want || (limited && time.Until(deadline) > telegramDirectWait) {
					t.Fatal("wrong deadline", tt)
				}
				return nil, io.EOF
			}}
			var log bytes.Buffer
			other := &tgTestDialer{dial: func(ctx context.Context, _ string) (net.Conn, error) {
				if ctx.Err() != nil {
					t.Fatal("inherited finished direct attempt")
				}
				return nil, os.ErrInvalid
			}}
			d := &telegramDialer{Dialer: direct, fallback: &telegramFallback{tag: tag, dialer: other, signal: &serverSignal{out: &log}}}
			_, err := d.DialContext(context.Background(), tt.network, M.ParseSocksaddr(tt.dest))
			if err == nil || !slices.Equal(direct.calls, []string{tt.dest}) {
				t.Fatal(tt, err, direct.calls)
			}
			if tt.want {
				if !slices.Equal(other.calls, []string{tt.dest}) || log.String() != "TELEGRAM 1 "+tag+" media_refused trying\nTELEGRAM 1 "+tag+" media_refused failed\n" {
					t.Fatal(tt, other.calls, log.String())
				}
			} else if len(other.calls) != 0 || log.Len() != 0 {
				t.Fatal("unrelated connection used reserve", tt)
			}
		}
	}
}

func TestTelegramAdditionalFilePeerIsWarpOnly(t *testing.T) {
	for _, dest := range []string{"91.108.56.113:443", "91.108.56.113:5222"} {
		for _, mode := range []string{"direct", "warp", "vless"} {
			original := &tgTestDialer{dial: func(context.Context, string) (net.Conn, error) {
				return nil, os.ErrDeadlineExceeded
			}}
			backup := &tgTestDialer{dial: func(context.Context, string) (net.Conn, error) {
				return nil, io.EOF
			}}
			d := &telegramDialer{Dialer: original}
			if mode != "direct" {
				d.fallback = &telegramFallback{tag: mode, dialer: backup, signal: new(serverSignal)}
			}
			_, err := d.DialContext(t.Context(), "tcp", M.ParseSocksaddr(dest))
			if !slices.Equal(original.calls, []string{dest}) {
				t.Fatal("original destination not tried first", original.calls)
			}
			if mode == "warp" {
				if !errors.Is(err, io.EOF) || !slices.Equal(backup.calls, []string{dest}) {
					t.Fatal("missing WARP retry on original port", dest, err, backup.calls)
				}
			} else if !errors.Is(err, os.ErrDeadlineExceeded) || len(backup.calls) != 0 {
				t.Fatal("new file rule changed another route", mode, err, backup.calls)
			}
		}
	}
}

func TestTelegramDirectSuccessDisabledAndCancellation(t *testing.T) {
	dest := M.ParseSocksaddr("149.154.175.56:443")
	for _, mode := range []string{"disabled", "success", "cancel"} {
		ctx, cancel := context.WithCancel(context.Background())
		other := &tgTestDialer{dial: func(context.Context, string) (net.Conn, error) {
			t.Fatal("unexpected fallback", mode)
			return nil, io.EOF
		}}
		local, peer := net.Pipe()
		d := &telegramDialer{Dialer: &tgTestDialer{dial: func(c context.Context, _ string) (net.Conn, error) {
			switch mode {
			case "disabled":
				if _, ok := c.Deadline(); ok {
					t.Fatal("deadline applied to unmodified direct route")
				}
				return nil, io.EOF
			case "cancel":
				cancel()
				return nil, io.EOF
			}
			return local, nil
		}}}
		if mode != "disabled" {
			d.fallback = &telegramFallback{tag: "warp", dialer: other, signal: &serverSignal{}}
		}
		conn, err := d.DialContext(ctx, "tcp", dest)
		cancel()
		local.Close()
		peer.Close()
		if (mode == "success" && (err != nil || conn != local)) || (mode == "cancel" && !errors.Is(err, context.Canceled)) ||
			(mode == "disabled" && !errors.Is(err, io.EOF)) {
			t.Fatal(mode, err)
		}
	}
}

func TestTelegramTimeoutAndReply(t *testing.T) {
	for _, received := range []bool{false, true} {
		var log bytes.Buffer
		pipe, server := net.Pipe()
		other := &tgTestDialer{dial: func(ctx context.Context, _ string) (net.Conn, error) {
			if ctx.Err() != nil {
				t.Fatal(ctx.Err())
			}
			return pipe, nil
		}}
		direct := &tgTestDialer{dial: func(context.Context, string) (net.Conn, error) { return nil, os.ErrDeadlineExceeded }}
		d := &telegramDialer{Dialer: direct, fallback: &telegramFallback{tag: "warp", dialer: other, signal: &serverSignal{out: &log}}}
		c, err := d.DialContext(context.Background(), "tcp", M.ParseSocksaddr("149.154.175.53:443"))
		if err != nil {
			t.Fatal(err)
		}
		_ = pipe.SetDeadline(time.Now().Add(2 * time.Second))
		start := "TELEGRAM 1 warp media_timeout trying\n"
		if log.String() != start {
			t.Fatal("a local pipe is not a reply", log.String())
		}
		result := "closed"
		if received {
			go func() { _, _ = server.Write([]byte("ok")) }()
			var b [2]byte
			if _, err := io.ReadFull(c, b[:]); err != nil || string(b[:]) != "ok" {
				t.Fatal(err)
			}
			result = "reply"
		}
		c.Close()
		server.Close()
		if log.String() != start+"TELEGRAM 1 warp media_timeout "+result+"\n" {
			t.Fatal(log.String())
		}
	}
}

func TestTelegramFallbackRequiresMatchingTransport(t *testing.T) {
	for _, tag := range []string{"direct", "proton", "member-1", "telegram-ws"} {
		if _, err := new(serverSignal).newTelegram(context.Background(), nil, nil, "telegram-ws", telegramOptions{Fallback: tag}); err == nil {
			t.Fatal(tag)
		}
	}
	for _, tt := range []struct {
		tag, kind string
		ok        bool
	}{
		{"warp", "warp", true}, {"vless", "vless", true}, {"vless", "priority", true},
		{"warp", "priority", false}, {"warp", "direct", false}, {"vless", "", false},
	} {
		out := &tgFakeOutput{kind: tt.kind}
		x := &telegram{outputs: out, fallback: &telegramFallback{tag: tt.tag}}
		if !slices.Equal(x.Dependencies(), []string{tt.tag}) {
			t.Fatal("dependency")
		}
		if err := x.Start(adapter.StartStateStart, nil); (err == nil) != tt.ok || (x.fallback.dialer != nil) != tt.ok {
			t.Fatal(tt, err)
		}
	}
}

type tgFakeOutput struct {
	adapter.OutboundManager
	kind string
}
type tgFakeNode struct {
	adapter.Outbound
	kind string
}

func (f *tgFakeNode) Type() string { return f.kind }
func (f *tgFakeNode) Tag() string  { return f.kind }
func (f *tgFakeOutput) Outbound(string) (adapter.Outbound, bool) {
	return &tgFakeNode{kind: f.kind}, f.kind != ""
}

func TestTelegramFallbackSessionTotals(t *testing.T) {
	for tag, want := range map[string]string{
		"warp":  "STATS 0 0 0 2 1 3 0",
		"vless": "STATS 0 0 0 2 3 1 0",
	} {
		m := &meter{telegram: &telegramFallback{tag: tag}}
		for _, route := range []string{"dpi", "telegram-ws", "telegram-ws", "telegram-ws", "vless", "warp"} {
			m.count(&tgFakeNode{kind: route})
		}
		if got := m.line(); got != "STATS 0 0 0 4 1 1 0" {
			t.Fatal(got)
		}
		m.telegram.seq.Add(2)
		for range 2 {
			if got := m.line(); got != want {
				t.Fatal(got)
			}
		}
	}
}

func TestTelegramFileRecoveryScope(t *testing.T) {
	warp := &telegramFallback{tag: "warp"}
	for _, tc := range []struct {
		host, addr string
		want       *telegramFileRoute
	}{
		{telegramMedia2, "149.154.167.222:443", &warp.media2},
		{telegramMedia2, "149.154.167.223:5222", &warp.media2},
		{telegramMedia4, "149.154.165.120:80", &warp.media4},
		{telegramMedia4, "149.154.166.120:443", &warp.media4},
		{telegramMedia2, "149.154.167.222:444", nil},
		{telegramMedia2, "149.154.167.224:443", nil},
		{telegramMedia2, "149.154.166.120:443", nil},
		{telegramMedia2, "example.com:443", nil},
		{"venus.web.telegram.org", "149.154.167.41:443", nil},
		{"vesta.web.telegram.org", "149.154.167.91:443", nil},
		{"", "149.154.167.222:443", nil},
	} {
		dest := M.ParseSocksaddr(tc.addr)
		if got := warp.fileRoute(tc.host, dest); got != tc.want {
			t.Fatal(tc.addr, "file route mismatch")
		}
		for _, other := range []*telegramFallback{nil, {tag: "vless"}, {tag: "direct"}} {
			if other.fileRoute(tc.host, dest) != nil {
				t.Fatal("route leaked", tc.addr)
			}
		}
	}
}

func TestTelegramFileRecoveryUsesFreshConnection(t *testing.T) {
	var log bytes.Buffer
	original := &tgTestDialer{dial: func(context.Context, string) (net.Conn, error) {
		t.Fatal("unexpected direct/WS dial")
		return nil, io.EOF
	}}
	a, b := net.Pipe()
	defer b.Close()
	backup := &tgTestDialer{dial: func(context.Context, string) (net.Conn, error) { return a, nil }}
	f := &telegramFallback{tag: "warp", dialer: backup, signal: &serverSignal{out: &log}}
	d := &telegramDialer{Dialer: original, host: telegramMedia2, fallback: f}
	f.media2.observe("media_stalled")
	if f.media4.recovery() != "" {
		t.Fatal("route leaked to another DC")
	}
	to := M.ParseSocksaddr("149.154.167.222:5222")
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := d.DialContext(ctx, "tcp", to); !errors.Is(err, context.Canceled) || log.Len() != 0 || len(backup.calls) != 0 {
		t.Fatal("cancelled attempt issued a dial", err)
	}
	c, err := d.DialContext(t.Context(), "tcp", to)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	if !slices.Equal(backup.calls, []string{to.String()}) || log.String() != "TELEGRAM 1 warp media_stalled trying\n" {
		t.Fatal(backup.calls, log.String())
	}
	b.SetDeadline(time.Now().Add(time.Second))
	go func() { _, _ = c.Write([]byte("new")) }()
	got := make([]byte, 3)
	if _, err := io.ReadFull(b, got); err != nil || string(got) != "new" {
		t.Fatal("unexpected preamble or replay", err)
	}
	go func() { _, _ = b.Write([]byte("ack")) }()
	if _, err := io.ReadFull(c, got); err != nil || string(got) != "ack" {
		t.Fatal(err)
	}
	c.Close()
	if log.String() != "TELEGRAM 1 warp media_stalled trying\nTELEGRAM 1 warp media_stalled reply\n" {
		t.Fatal(log.String())
	}
}
