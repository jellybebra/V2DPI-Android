package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strings"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

type exitReport struct {
	country          string
	warp, udp        bool
	ms, kbps, upload int64
}

// The IP is only used to validate Cloudflare's response. Never send it to the UI.
func readTrace(text string) (country string, warp bool) {
	var ip netip.Addr
	var mode string
	for _, line := range strings.Split(text, "\n") {
		key, v, _ := strings.Cut(strings.TrimSpace(line), "=")
		switch key {
		case "ip":
			ip, _ = netip.ParseAddr(v)
		case "loc":
			country = v
		case "warp":
			mode = v
		}
	}
	if mode != "on" && mode != "plus" && mode != "off" {
		return "", false
	}
	warp = mode != "off"
	if !ip.IsGlobalUnicast() || ip.IsPrivate() || len(country) != 2 || country[0] < 'A' || country[0] > 'Z' || country[1] < 'A' || country[1] > 'Z' {
		return "", false
	}
	return
}

func checkExit(ctx context.Context, d probeDialer, udp, speed bool) exitReport {
	t := &http.Transport{DisableKeepAlives: true, DisableCompression: true,
		TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12}, MaxResponseHeaderBytes: 32768,
		DialContext: func(_ context.Context, _ string, address string) (net.Conn, error) {
			return d.DialContext(ctx, "tcp", M.ParseSocksaddr(address))
		}}
	defer t.CloseIdleConnections()
	var report exitReport
	start := time.Now()
	req, _ := http.NewRequestWithContext(ctx, "GET", "https://1.1.1.1/cdn-cgi/trace", nil)
	resp, err := t.RoundTrip(req)
	if err != nil {
		return report
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, 8193))
	resp.Body.Close()
	if err != nil || len(b) > 8192 || resp.StatusCode != 200 {
		return report
	}
	report.country, report.warp = readTrace(string(b))
	if report.country == "" {
		return exitReport{}
	}
	report.ms = max(1, time.Since(start).Milliseconds())
	if udp {
		report.udp = checkDatagram(ctx, d, "1.1.1.1:53") || checkDatagram(ctx, d, "8.8.8.8:53")
	}
	if speed && (!udp || report.udp) {
		report.kbps = transferSpeed(ctx, t, false)
		report.upload = transferSpeed(ctx, t, true)
	}
	return report
}

// Only synthetic bytes go to the speed test. Never read a file, browsing
// traffic or the subscription. Failure of an optional test is not a failed exit.
func transferSpeed(ctx context.Context, transport http.RoundTripper, upload bool) int64 {
	const size = 262144
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, "GET", "https://speed.cloudflare.com/__down?bytes=262144", nil)
	if upload {
		req, _ = http.NewRequestWithContext(ctx, "POST", "https://speed.cloudflare.com/__up", bytes.NewReader(make([]byte, size)))
		req.Header.Set("Content-Type", "application/octet-stream")
	}
	start := time.Now()
	resp, err := transport.RoundTrip(req)
	if err != nil {
		return 0
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return 0
	}
	n, err := io.Copy(io.Discard, io.LimitReader(resp.Body, size+1))
	if err != nil || n > size || (!upload && n != size) {
		return 0
	}
	return 8 * size / max(1, time.Since(start).Milliseconds())
}

func (r exitReport) write(w io.Writer, i int) {
	country := r.country
	if country == "" {
		country = "-"
	}
	fmt.Fprintf(w, "EXIT %d %d %s %t %t %d %d\n", i, r.ms, country, r.warp, r.udp, r.kbps, r.upload)
}

func measureRoutes(manager adapter.OutboundManager, w io.Writer, mode string) error {
	var nodes []adapter.Outbound
	finder := strings.HasPrefix(mode, "find")
	if finder {
		for i := 0; i < maxMembers; i++ {
			member, ok := manager.Outbound(fmt.Sprintf("member-%d", i))
			if !ok {
				break
			}
			if member.Type() != "vless" {
				return os.ErrInvalid
			}
			nodes = append(nodes, member)
		}
	} else if mode == "warp" || mode == "proton" {
		node, ok := manager.Outbound(mode)
		if ok {
			nodes = append(nodes, node)
		}
	}
	if len(nodes) == 0 {
		return os.ErrInvalid
	}
	type result struct {
		i      int
		report exitReport
	}
	out := make(chan result, len(nodes))
	timeout := 15 * time.Second
	udp, speed := true, false
	if finder {
		udp, speed = strings.Contains(mode, "-udp"), strings.Contains(mode, "-speed")
		timeout = 5500 * time.Millisecond
		if udp {
			timeout += 3 * time.Second
		}
		if speed {
			timeout += 10 * time.Second
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	for i, node := range nodes {
		go func() { out <- result{i, checkExit(ctx, node, udp, speed)} }()
	}
	for range nodes {
		r := <-out
		r.report.write(w, r.i)
	}
	fmt.Fprintln(w, "DONE")
	return nil
}
