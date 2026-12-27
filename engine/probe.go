package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

const maxMembers = 8

// The same probe is used for an explicit check, a manual switch and the
// automatic route. Never use a direct transport if a VLESS member fails.
type probeTargets struct {
	https, udp []string
	roots      *x509.CertPool
}

var publicTargets = probeTargets{
	https: []string{"https://www.gstatic.com/generate_204", "https://www.cloudflare.com/cdn-cgi/trace"},
	udp:   []string{"1.1.1.1:53", "8.8.8.8:53"},
}

type probeResult struct {
	latency int64
	status  string
}

func (r probeResult) healthy() bool { return r.status == "ok" }
func (r probeResult) String() string {
	if r.status == "" {
		return "0:wait"
	}
	return fmt.Sprintf("%d:%s", r.latency, r.status)
}

type probeDialer interface {
	DialContext(context.Context, string, M.Socksaddr) (net.Conn, error)
}

func (targets probeTargets) check(ctx context.Context, d probeDialer) probeResult {
	result := probeResult{status: "https"}
	for _, endpoint := range targets.https {
		if ctx.Err() != nil {
			return result
		}
		start := time.Now()
		if targets.web(ctx, d, endpoint) {
			result = probeResult{latency: max(1, time.Since(start).Milliseconds()), status: "dns"}
			break
		}
	}
	if result.latency == 0 {
		return result
	}
	for _, address := range targets.udp {
		if ctx.Err() != nil {
			return result
		}
		if checkDatagram(ctx, d, address) {
			result.status = "ok"
			break
		}
	}
	return result
}

func (targets probeTargets) web(parent context.Context, d probeDialer, endpoint string) bool {
	ctx, cancel := context.WithTimeout(parent, 3*time.Second)
	defer cancel()
	t := &http.Transport{
		DisableKeepAlives:      true,
		TLSClientConfig:        &tls.Config{RootCAs: targets.roots, MinVersion: tls.VersionTLS12},
		MaxResponseHeaderBytes: 64 << 10,
		DialContext: func(_ context.Context, _ string, address string) (net.Conn, error) {
			return d.DialContext(ctx, "tcp", M.ParseSocksaddr(address))
		},
	}
	defer t.CloseIdleConnections()
	req, err := http.NewRequestWithContext(ctx, "GET", endpoint, nil)
	if err != nil || req.URL.Scheme != "https" {
		return false
	}
	resp, err := t.RoundTrip(req) // do not follow a captive portal
	if err != nil {
		return false
	}
	resp.Body.Close()
	return resp.StatusCode == 204 || resp.StatusCode == 200
}

func checkDatagram(parent context.Context, d probeDialer, address string) bool {
	ctx, cancel := context.WithTimeout(parent, 2*time.Second)
	defer cancel()
	conn, err := d.DialContext(ctx, "udp", M.ParseSocksaddr(address))
	if err != nil {
		return false
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	deadline, _ := ctx.Deadline()
	_ = conn.SetDeadline(deadline)
	q := new(dns.Msg).SetQuestion("example.com.", dns.TypeA)
	wire, err := q.Pack()
	if err != nil {
		return false
	}
	if n, err := conn.Write(wire); err != nil || n != len(wire) {
		return false
	}
	b := make([]byte, 4096)
	n, err := conn.Read(b)
	if err != nil {
		return false
	}
	var m dns.Msg
	if m.Unpack(b[:n]) != nil || !m.Response || m.Truncated || m.Id != q.Id || m.Rcode != dns.RcodeSuccess ||
		len(m.Question) != 1 || m.Question[0] != q.Question[0] {
		return false
	}
	for _, answer := range m.Answer {
		if a, ok := answer.(*dns.A); ok && a.A.To4() != nil && strings.EqualFold(a.Hdr.Name, q.Question[0].Name) {
			return true
		}
	}
	return false
}

type indexedResult struct {
	i      int
	result probeResult
}

func parallelChecks(ctx context.Context, members []adapter.Outbound, check func(context.Context, probeDialer) probeResult) <-chan indexedResult {
	reports := make(chan indexedResult, len(members))
	for i, member := range members {
		go func() { reports <- indexedResult{i, check(ctx, member)} }()
	}
	return reports
}

// A one-shot batch runs in a separate process, without a TUN device.
func runProbes(manager adapter.OutboundManager, w io.Writer) error {
	var nodes []adapter.Outbound
	for i := 0; i < maxMembers; i++ {
		v, ok := manager.Outbound(fmt.Sprintf("member-%d", i))
		if !ok {
			break
		}
		if v.Type() != "vless" {
			return os.ErrInvalid
		}
		nodes = append(nodes, v)
	}
	if len(nodes) == 0 {
		return os.ErrInvalid
	}
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	reports := parallelChecks(ctx, nodes, publicTargets.check)
	for range nodes {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case r := <-reports:
			fmt.Fprintf(w, "CHECK %d %s\n", r.i, r.result)
		}
	}
	fmt.Fprintln(w, "DONE")
	return nil
}
