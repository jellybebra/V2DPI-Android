package main

import (
	"context"
	"crypto/x509"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	M "github.com/sagernet/sing/common/metadata"
)

func TestPrioritySelectionAndReturn(t *testing.T) {
	p := priorityPolicy{active: 1, members: make([]memberHealth, 2)}
	p.members[0].eligible = true
	ok, bad := probeResult{80, "ok"}, probeResult{0, "https"}
	start := time.Now()
	for _, step := range []struct {
		at, selected  int
		first, second probeResult
	}{
		{0, 1, ok, ok}, {10, 1, bad, ok}, {20, 2, bad, ok},
		{30, 2, ok, ok}, {40, 2, ok, ok}, {89, 2, ok, ok}, {90, 1, ok, ok},
		{100, 1, bad, bad}, {110, 0, bad, bad}, {120, 0, ok, bad}, {130, 1, ok, bad},
	} {
		if got := p.choose(start.Add(time.Duration(step.at)*time.Second), []probeResult{step.first, step.second}); got != step.selected {
			t.Fatalf("after %d seconds wanted %d got %d", step.at, step.selected, got)
		}
	}
}

type probeStub struct {
	outbound.Adapter
	badDNS              bool
	httpCalls, udpCalls atomic.Int32
}

func (d *probeStub) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	if network == "tcp" {
		d.httpCalls.Add(1)
		return new(net.Dialer).DialContext(ctx, network, to.String())
	}
	d.udpCalls.Add(1)
	if to.String() != "192.0.2.1:53" {
		return nil, errors.New("wrong resolver")
	}
	a, b := net.Pipe()
	go func() {
		defer b.Close()
		buf := make([]byte, 4096)
		n, err := b.Read(buf)
		if err != nil {
			return
		}
		var q dns.Msg
		if q.Unpack(buf[:n]) != nil {
			return
		}
		rep := new(dns.Msg).SetReply(&q)
		if d.badDNS {
			rep.Id++
		}
		rr, _ := dns.NewRR("example.com. 30 IN A 192.0.2.10")
		rep.Answer = []dns.RR{rr}
		wire, _ := rep.Pack()
		b.Write(wire)
	}()
	return a, nil
}
func (d *probeStub) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, errors.New("unavailable")
}

func TestProbeRequiresRealHTTPSAndValidDatagram(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/redirect" {
			http.Redirect(w, r, "/", http.StatusFound)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	roots := x509.NewCertPool()
	roots.AddCert(srv.Certificate())
	for _, tt := range []struct {
		path, expect string
		badID        bool
		udp          int32
	}{{"/", "ok", false, 1}, {"/", "dns", true, 1}, {"/redirect", "https", false, 0}} {
		d := &probeStub{badDNS: tt.badID}
		h := probeTargets{https: []string{srv.URL + tt.path}, udp: []string{"192.0.2.1:53"}, roots: roots}
		if r := h.check(context.Background(), d); r.status != tt.expect || d.httpCalls.Load() != 1 || d.udpCalls.Load() != tt.udp {
			t.Fatalf("%v: %s", tt, r)
		}
	}
}

type reportsChan chan string

func (ch reportsChan) Write(b []byte) (int, error) { ch <- string(b); return len(b), nil }

func TestPriorityStartupAndNetworkReset(t *testing.T) {
	for _, test := range []struct {
		name  string
		delay time.Duration
		ok    bool
		want  int
	}{
		{"primary answers during grace", 5 * time.Millisecond, true, 1},
		{"bad primary", 0, false, 2},
		{"primary too slow", 300 * time.Millisecond, true, 2},
	} {
		t.Run(test.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			first, second := &probeStub{}, &probeStub{}
			p := priorityRoute{nodes: []adapter.Outbound{first, second}, ready: make(chan struct{}),
				waiters: make(chan struct{}, 2), reset: make(chan struct{}, 1)}
			check := func(c context.Context, d probeDialer) probeResult {
				if d == first {
					select {
					case <-c.Done():
						return probeResult{0, "https"}
					case <-time.After(test.delay):
					}
					if !test.ok {
						return probeResult{0, "https"}
					}
				}
				return probeResult{10, "ok"}
			}
			lines := make(reportsChan, 10)
			stop := make(chan struct{})
			go func() { defer close(stop); p.monitor(ctx, lines, check, time.Minute, 80*time.Millisecond) }()
			got, err := p.selected(ctx)
			if err != nil || got != p.nodes[test.want-1] {
				t.Fatal("wrong starting member", err)
			}
			select {
			case line := <-lines:
				if !strings.HasPrefix(line, fmt.Sprintf("POOL %d ", test.want)) {
					t.Fatal("wrong selected index")
				}
			case <-ctx.Done():
				t.Fatal("no selection reported")
			}
			p.changed()
			for {
				select {
				case line := <-lines:
					if strings.HasPrefix(line, "POOL -1 ") {
						cancel()
						<-stop
						return
					}
				case <-ctx.Done():
					t.Fatal("network event ignored")
				}
			}
		})
	}
}
func TestPriorityNeverFallsBackToDirect(t *testing.T) {
	p := priorityRoute{ready: make(chan struct{}), waiters: make(chan struct{}, 1)}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := p.selected(ctx); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	close(p.ready)
	if _, err := p.DialContext(context.Background(), "tcp", M.Socksaddr{}); !errors.Is(err, errNoServer) {
		t.Fatal(err)
	}
	if _, err := p.ListenPacket(context.Background(), M.Socksaddr{}); !errors.Is(err, errNoServer) {
		t.Fatal(err)
	}
}
