package main

import (
	"context"
	"net"
	"strings"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

// These are the only two same-group pairs measured by the desktop player.
// The original IP is always tried first. No remote address, wildcard or
// second hostname can be supplied by a downloaded catalog.
func mediaSpare(name string) string {
	switch name {
	case "rr1---sn-gvnuxaxjvh-3gg6.googlevideo.com":
		return "rr2---sn-gvnuxaxjvh-3gg6.googlevideo.com"
	case "rr5---sn-gvnuxaxjvh-3ggz.googlevideo.com":
		return "rr6---sn-gvnuxaxjvh-3ggz.googlevideo.com"
	}
	return ""
}

func (m *mobile) spareFor(ctx context.Context, network string, to M.Socksaddr) string {
	if len(m.spares) == 0 || network != "tcp" || to.Port != 443 || !to.Addr.Is4() ||
		!to.Addr.IsGlobalUnicast() || to.Addr.IsPrivate() {
		return ""
	}
	meta := adapter.ContextFrom(ctx)
	if meta == nil || meta.Protocol != "tls" {
		return ""
	}
	return m.spares[strings.ToLower(strings.TrimSuffix(meta.Domain, "."))]
}

const mediaConnectDelay = 1200 * time.Millisecond

// Race only the TCP handshake. Both attempts use the protected direct
// dialer and the spare uses its configured resolver. Neither socket sees
// any bytes from the client until the winner is handed to recordConn.
func (m *mobile) dialMedia(parent context.Context, primary, spare M.Socksaddr) (net.Conn, error) {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	type result struct {
		conn  net.Conn
		err   error
		first bool
	}
	// Unbuffered handoff gives the caller exclusive ownership of the winner.
	// A late successful dial must close its own socket after cancellation.
	results := make(chan result)
	start := func(to M.Socksaddr, first bool) {
		attempt := adapter.OverrideContext(ctx)
		go func() {
			if attempt.Err() != nil {
				return
			}
			conn, err := m.Outbound.DialContext(attempt, "tcp", to)
			select {
			case results <- result{conn, err, first}:
			case <-attempt.Done():
				if conn != nil {
					_ = conn.Close()
				}
			}
		}()
	}
	start(primary, true)
	timer := time.NewTimer(mediaConnectDelay)
	defer timer.Stop()
	delay := timer.C
	var primaryErr error
	for remaining := 2; remaining > 0; {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-delay:
			delay = nil
			start(spare, false)
		case r := <-results:
			if r.err == nil && ctx.Err() == nil {
				return r.conn, nil
			}
			if r.conn != nil {
				_ = r.conn.Close()
			}
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			remaining--
			if r.first {
				primaryErr = r.err
				if delay != nil {
					delay = nil
					start(spare, false)
				}
			}
		}
	}
	return nil, primaryErr
}
