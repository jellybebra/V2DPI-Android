package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/protocol/vless"
	M "github.com/sagernet/sing/common/metadata"
)

// Observe ordinary dials only. No probes, addresses, errors or per-site history
// are sent to the app. A successful dial does not certify application delivery.
type serverSignal struct {
	mu     sync.Mutex
	failed bool
	out    io.Writer
	pool   *priorityRoute
}

func (s *serverSignal) start(w io.Writer) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.out = w
	if s.failed {
		fmt.Fprintln(w, "SERVER_FAILED")
	}
}

func (s *serverSignal) result(err error) {
	if errors.Is(err, context.Canceled) {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed == (err != nil) {
		return
	}
	s.failed = err != nil
	if s.out == nil {
		return
	} // READY is always written first.
	if s.failed {
		fmt.Fprintln(s.out, "SERVER_FAILED")
	} else {
		fmt.Fprintln(s.out, "SERVER_RECOVERED")
	}
}

type observedVLESS struct {
	*vless.Outbound
	signal *serverSignal
}

func (s *serverSignal) create(ctx context.Context, r adapter.Router, l log.ContextLogger, tag string, settings serverOptions) (adapter.Outbound, error) {
	if tag != "vless" {
		// A failed probe on an unused member must not flag the active route.
		s = &serverSignal{}
	}
	o := settings.VLESSOutboundOptions
	if settings.Transport.Type != "" || settings.VerifyKey != "" || settings.ECH != "" || settings.SpiderX != "" || o.Flow == "xtls-rprx-vision-udp443" ||
		(o.TLS != nil && o.TLS.Reality != nil && o.TLS.Reality.Enabled) {
		return newDesktopVLESS(ctx, tag, settings, s)
	}
	ob, err := vless.NewOutbound(ctx, r, l, tag, o)
	if err != nil {
		return nil, err
	}
	v, ok := ob.(*vless.Outbound)
	if !ok {
		return nil, errors.New("unexpected VLESS outbound type")
	}
	return &observedVLESS{v, s}, nil
}

func (v *observedVLESS) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	conn, err := v.Outbound.DialContext(ctx, network, to)
	v.signal.result(err)
	return conn, err
}

func (v *observedVLESS) ListenPacket(ctx context.Context, to M.Socksaddr) (net.PacketConn, error) {
	conn, err := v.Outbound.ListenPacket(ctx, to)
	v.signal.result(err)
	return conn, err
}
