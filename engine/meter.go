package main

import (
	"context"
	"fmt"
	"net"
	"sync/atomic"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/bufio"
	N "github.com/sagernet/sing/common/network"
)

// No destinations, packet data or client identifiers are retained.
// Read from the TUN means traffic sent by an application on this device.
type meter struct {
	up, down           atomic.Int64
	direct, dpi, vless atomic.Int64
	warp, proton       atomic.Int64
}

func (m *meter) count(out adapter.Outbound) {
	if out == nil {
		return
	}
	switch out.Tag() {
	case "dpi", "telegram-ws":
		m.dpi.Add(1)
	case "vless":
		m.vless.Add(1)
	case "warp":
		m.warp.Add(1)
	case "proton":
		m.proton.Add(1)
	case "direct":
		m.direct.Add(1)
	}
}

func (m *meter) RoutedConnection(_ context.Context, conn net.Conn, _ adapter.InboundContext, _ adapter.Rule, out adapter.Outbound) net.Conn {
	m.count(out)
	return bufio.NewInt64CounterConn(conn, []*atomic.Int64{&m.up}, []*atomic.Int64{&m.down})
}
func (m *meter) RoutedPacketConnection(_ context.Context, conn N.PacketConn, _ adapter.InboundContext, _ adapter.Rule, out adapter.Outbound) N.PacketConn {
	m.count(out)
	return bufio.NewInt64CounterPacketConn(conn, []*atomic.Int64{&m.up}, nil, []*atomic.Int64{&m.down}, nil)
}
func (m *meter) RoutedFlow(_ context.Context, _ adapter.InboundContext, _ adapter.Rule, out adapter.Outbound) tun.FlowTracker {
	m.count(out)
	return m
}
func (m *meter) AttachFlow(tun.FlowHandle)     {}
func (m *meter) CountForward(n int)            { m.up.Add(int64(n)) }
func (m *meter) CountReverse(n int)            { m.down.Add(int64(n)) }
func (m *meter) FlowEstablished()              {}
func (m *meter) CloseFlow(tun.FlowCloseReason) {}
func (m *meter) line() string {
	return fmt.Sprintf("STATS %d %d %d %d %d %d %d", m.down.Load(), m.up.Load(), m.direct.Load(), m.dpi.Load(), m.vless.Load(), m.warp.Load(), m.proton.Load())
}
