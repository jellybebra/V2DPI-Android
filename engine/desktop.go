package main

import (
	"context"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net"
	"strings"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/bufio"
	"github.com/sagernet/sing/common/bufio/deadline"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/xtls/xray-core/app/dispatcher"
	"github.com/xtls/xray-core/app/proxyman"
	_ "github.com/xtls/xray-core/app/proxyman/inbound"
	_ "github.com/xtls/xray-core/app/proxyman/outbound"
	xlog "github.com/xtls/xray-core/common/log"
	xn "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/protocol"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/proxy/vless"
	vo "github.com/xtls/xray-core/proxy/vless/outbound"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/reality"
	_ "github.com/xtls/xray-core/transport/internet/tcp"
	xt "github.com/xtls/xray-core/transport/internet/tls"
)

// Both engines run inside the same Android service process. Xray has one
// outbound, no listeners, no routing policy and no independent resolver.
// Only the configured connection is handed to each Xray instance.
type serverOptions struct {
	option.VLESSOutboundOptions
	Transport linkTransport `json:"link_transport,omitempty"`
	VerifyKey string        `json:"verify_key,omitempty"`
	SpiderX   string        `json:"spider_x,omitempty"`
	ECH       string        `json:"ech_config_list,omitempty"`
}

type quietLog struct{}

func (quietLog) Handle(xlog.Message) {}

type dialKey struct{}
type serverDialer struct {
	net    N.Dialer
	addr   M.Socksaddr
	signal *serverSignal
	warp   bool
}

// Use Xray's system dialer hook once. Keep the actual protected Android
// dialer scoped to this request. A missing context must fail closed.
type vpnDialer struct{}

func (vpnDialer) DestIpAddress() xn.IP { return nil }
func (vpnDialer) Dial(ctx context.Context, _ xn.Address, dest xn.Destination, sock *internet.SocketConfig) (net.Conn, error) {
	d, ok := ctx.Value(dialKey{}).(*serverDialer)
	if sock != nil && sock.Mark != 0 {
		value, found := transportDialers.Load(sock.Mark)
		if !found || (ok && d != value) {
			return nil, errors.New("unregistered transport")
		}
		d, ok = value.(*serverDialer)
	}
	if !ok || d == nil || dest.Address == nil || ((d.warp && dest.Network != xn.Network_UDP) || (!d.warp && dest.Network != xn.Network_TCP)) ||
		dest.Port != xn.Port(d.addr.Port) || !strings.EqualFold(dest.Address.String(), d.addr.AddrString()) {
		return nil, errors.New("invalid outbound endpoint")
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if d.warp {
		packet, err := d.net.ListenPacket(ctx, d.addr)
		if err != nil {
			return nil, err
		}
		if err := prepareWarp(ctx, packet, d.addr.UDPAddr()); err != nil {
			packet.Close()
			return nil, err
		}
		return &xn.PacketConnWrapper{PacketConn: packet, Dest: d.addr.UDPAddr()}, nil
	}
	conn, err := d.net.DialContext(ctx, "tcp", d.addr)
	if err != nil && ctx.Err() == nil {
		d.signal.result(err)
	}
	return conn, err
}

func init() {
	xlog.RegisterHandler(quietLog{})
	internet.UseAlternativeSystemDialer(vpnDialer{})
}

func desktopConfig(o serverOptions) (*core.Config, error) {
	return buildDesktopConfig(o, 0)
}

func buildDesktopConfig(o serverOptions, id int32) (*core.Config, error) {
	tls := o.TLS
	if tls == nil || !tls.Enabled || tls.Insecure || tls.ServerName == "" || o.UUID == "" || o.Server == "" || o.ServerPort == 0 {
		return nil, errors.New("missing secure VLESS options")
	}
	fp := ""
	if tls.UTLS != nil && tls.UTLS.Enabled {
		fp = tls.UTLS.Fingerprint
	}
	if fp != "" && xt.GetFingerprint(fp) == nil {
		return nil, errors.New("unsupported TLS fingerprint")
	}
	var sec *serial.TypedMessage
	if r := tls.Reality; r != nil && r.Enabled {
		pk, err := base64.RawURLEncoding.DecodeString(r.PublicKey)
		if err != nil || len(pk) != 32 || len(r.ShortID) > 16 || fp == "" || o.ECH != "" {
			return nil, errors.New("invalid REALITY settings")
		}
		sid := make([]byte, 8)
		if _, err = hex.Decode(sid, []byte(r.ShortID)); err != nil {
			return nil, errors.New("invalid REALITY short ID")
		}
		path := o.SpiderX
		if path == "" {
			path = "/"
		}
		if !strings.HasPrefix(path, "/") || strings.HasPrefix(path, "//") || strings.ContainsAny(path, "?#\\\x00\r\n") {
			return nil, errors.New("invalid REALITY path")
		}
		verify, err := base64.RawURLEncoding.DecodeString(o.VerifyKey)
		if err != nil || len(verify) != 0 && len(verify) != 1952 {
			return nil, errors.New("invalid REALITY verification key")
		}
		sec = serial.ToTypedMessage(&reality.Config{
			Mldsa65Verify: verify,
			ServerName:    tls.ServerName, PublicKey: pk, ShortId: sid, Fingerprint: fp,
			SpiderX: path, SpiderY: make([]int64, 10),
		})
	} else {
		if o.SpiderX != "" || o.VerifyKey != "" {
			return nil, errors.New("unexpected REALITY path")
		}
		if o.ECH != "" {
			b, err := base64.StdEncoding.DecodeString(o.ECH)
			if err != nil || len(b) < 7 || len(b) > 3072 || int(b[0])<<8|int(b[1]) != len(b)-2 {
				return nil, errors.New("invalid embedded ECH configuration")
			}
		}
		sec = serial.ToTypedMessage(&xt.Config{
			ServerName: tls.ServerName, Fingerprint: fp,
			NextProtocol: tls.ALPN, EchConfigList: o.ECH,
		})
	}
	// Match the desktop importer for both forms of Vision.
	flow := o.Flow
	if flow == "xtls-rprx-vision" {
		flow = "xtls-rprx-vision-udp443"
	}
	if flow != "" && flow != "xtls-rprx-vision-udp443" {
		return nil, errors.New("unsupported VLESS flow")
	}
	account := &vless.Account{Id: o.UUID, Flow: flow, Encryption: "none"}
	user := &protocol.User{Account: serial.ToTypedMessage(account)}
	endpoint := &protocol.ServerEndpoint{
		Address: xn.NewIPOrDomain(xn.ParseAddress(o.Server)),
		Port:    uint32(o.ServerPort), User: user,
	}
	stream := &internet.StreamConfig{
		ProtocolName: "tcp", SecurityType: sec.Type,
		SecuritySettings: []*serial.TypedMessage{sec},
	}
	if err := o.Transport.configure(stream, id); err != nil {
		return nil, err
	}
	return singleOutbound("vless", stream, serial.ToTypedMessage(&vo.Config{Vnext: endpoint})), nil
}
func singleOutbound(tag string, stream *internet.StreamConfig, settings *serial.TypedMessage) *core.Config {
	return &core.Config{
		App: []*serial.TypedMessage{
			serial.ToTypedMessage(&dispatcher.Config{}),
			serial.ToTypedMessage(&proxyman.InboundConfig{}),
			serial.ToTypedMessage(&proxyman.OutboundConfig{}),
		},
		Outbound: []*core.OutboundHandlerConfig{{
			Tag:            tag,
			SenderSettings: serial.ToTypedMessage(&proxyman.SenderConfig{StreamSettings: stream}),
			ProxySettings:  settings,
		}},
	}
}

type xrayOutbound struct {
	outbound.Adapter
	client      *core.Instance
	transport   serverDialer
	transportID int32
}

func newDesktopVLESS(ctx context.Context, tag string, o serverOptions, s *serverSignal) (adapter.Outbound, error) {
	var id int32
	if o.Transport.Type != "" {
		id = transportID.Add(1)
	}
	cfg, err := buildDesktopConfig(o, id)
	if err != nil {
		return nil, err
	}
	d, err := dialer.New(ctx, o.DialerOptions, o.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	client, err := core.New(cfg)
	if err != nil {
		return nil, errors.New("invalid Xray client configuration")
	}
	return &xrayOutbound{
		Adapter:     outbound.NewAdapterWithDialerOptions("vless", tag, o.Network.Build(), o.DialerOptions),
		client:      client,
		transportID: id,
		transport:   serverDialer{net: d, addr: o.ServerOptions.Build(), signal: s},
	}, nil
}

func (d *xrayOutbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		scope.Add(d.client.Close)
		if d.transportID != 0 {
			transportDialers.Store(d.transportID, &d.transport)
			scope.Add(func() error { transportDialers.Delete(d.transportID); return nil })
		}
	}
	if stage == adapter.StartStateStart {
		return d.client.Start()
	}
	return nil
}

func (d *xrayOutbound) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if !to.IsValid() || to.Port == 0 {
		return nil, errors.New("invalid destination")
	}
	addr := xn.ParseAddress(to.AddrString())
	var dest xn.Destination
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		dest = xn.TCPDestination(addr, xn.Port(to.Port))
	case N.NetworkUDP:
		dest = xn.UDPDestination(addr, xn.Port(to.Port))
	default:
		return nil, errors.New("invalid network")
	}
	// core.Dial dispatches asynchronously. The caller can cancel its dial
	// context as soon as we return, so tie Xray to the stream's lifetime.
	run, cancel := context.WithCancel(context.WithoutCancel(ctx))
	c := &serverStream{signal: d.transport.signal, cancel: cancel}
	run = context.WithValue(run, dialKey{}, &d.transport)
	conn, err := core.Dial(session.TrackedConnectionError(run, c), d.client, dest)
	if err != nil {
		cancel()
		c.SubmitError(err)
		return nil, err
	}
	c.Conn = conn
	// Xray's in-memory pipe accepts read deadlines but does not enforce them.
	return deadline.NewConn(c), nil
}

func (d *xrayOutbound) ListenPacket(ctx context.Context, to M.Socksaddr) (net.PacketConn, error) {
	c, err := d.DialContext(ctx, "udp", to)
	if err != nil {
		return nil, err
	}
	return bufio.NewUnbindPacketConnWithAddr(c, to), nil
}

// core.Dial returns a local pipe before the server handshake has finished.
// Report recovery only after the first actual reply.
type serverStream struct {
	net.Conn
	signal *serverSignal
	first  sync.Once
	cancel context.CancelFunc
}

func (c *serverStream) Read(b []byte) (int, error) {
	n, err := c.Conn.Read(b)
	if n > 0 {
		c.first.Do(func() { c.signal.result(nil) })
	}
	return n, err
}

// Only connection setup failures belong to the server indicator. Closing a
// tab or an error after payload has arrived should not trigger a warning.
func (c *serverStream) SubmitError(err error) {
	if err != nil && !errors.Is(err, context.Canceled) && !errors.Is(err, net.ErrClosed) {
		c.first.Do(func() { c.signal.result(err) })
	}
}

func (c *serverStream) Close() error {
	c.first.Do(func() {})
	c.cancel()
	return c.Conn.Close()
}
