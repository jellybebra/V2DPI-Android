package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"sync"
	"sync/atomic"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

const telegramDirectWait = 800 * time.Millisecond

func telegramPort(port uint16) bool {
	return port == 80 || port == 443 || port == 5222
}

// Only peers seen timing out during native playback are eligible. The
// additional file peer was verified on WARP only. Keep the existing scope
// for VLESS and leave even adjacent addresses on their original route.
func (f *telegramFallback) mediaPeer(to M.Socksaddr) bool {
	if !telegramPort(to.Port) || !to.IsIP() {
		return false
	}
	switch to.Addr.String() {
	case "149.154.175.53", "149.154.175.56":
		return true
	case "91.108.56.113":
		return f.tag == "warp" && (to.Port == 443 || to.Port == 5222)
	}
	return false
}

type telegramFallback struct {
	tag            string
	dialer         N.Dialer
	signal         *serverSignal
	seq            atomic.Uint64
	media2, media4 telegramFileRoute
}

func (f *telegramFallback) fileRoute(host string, to M.Socksaddr) *telegramFileRoute {
	if f == nil || f.tag != "warp" || !telegramPort(to.Port) || !to.IsIP() || telegramEndpoint(to.Addr.String()) != host {
		return nil
	}
	switch host {
	case telegramMedia2:
		return &f.media2
	case telegramMedia4:
		return &f.media4
	}
	return nil
}

// Only the connect phase is retried. In particular we never send the
// preamble twice, race transfers or move an open stream to another exit.
func (f *telegramFallback) dial(ctx context.Context, direct N.Dialer, to M.Socksaddr) (net.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	first, cancel := context.WithTimeout(ctx, telegramDirectWait)
	c, err := direct.DialContext(first, "tcp", to)
	var netErr net.Error
	timeout := errors.Is(first.Err(), context.DeadlineExceeded) || errors.Is(err, context.DeadlineExceeded) ||
		(errors.As(err, &netErr) && netErr.Timeout())
	cancel()
	if ctx.Err() != nil {
		if c != nil {
			_ = c.Close()
		}
		return nil, ctx.Err()
	}
	if err == nil {
		return c, nil
	}
	reason := "refused"
	if timeout {
		reason = "timeout"
	}
	if f.mediaPeer(to) || telegramMediaHost(telegramEndpoint(to.Addr.String())) {
		reason = "media_" + reason
	}
	return f.backup(ctx, to, reason)
}

func (f *telegramFallback) backup(ctx context.Context, to M.Socksaddr, reason string) (net.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	id := f.seq.Add(1)
	report := func(result string) {
		s := f.signal
		s.mu.Lock()
		defer s.mu.Unlock()
		if s.out != nil {
			// Per-session ID and fixed vocabulary only. No addresses, account
			// identifiers or underlying error text enter the status pipe.
			fmt.Fprintln(s.out, "TELEGRAM", id, f.tag, reason, result)
		}
	}
	report("trying")
	c, err := f.dialer.DialContext(ctx, "tcp", to)
	if err != nil {
		report("failed")
		return nil, err
	}
	// Xray's Dial can return a local pipe before the server replies.
	return &telegramResponse{Conn: c, report: report}, nil
}

type telegramResponse struct {
	net.Conn
	once   sync.Once
	report func(string)
}

func (c *telegramResponse) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 {
		c.once.Do(func() { c.report("reply") })
	}
	return n, err
}

func (c *telegramResponse) Close() error {
	err := c.Conn.Close()
	c.once.Do(func() { c.report("closed") })
	return err
}
