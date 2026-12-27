package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/x509"
	_ "embed"
	"encoding/base64"
	"errors"
	"net"
	"net/netip"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	xn "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/protocol"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/core"
	xm "github.com/xtls/xray-core/proxy/masque"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/masque"
	xt "github.com/xtls/xray-core/transport/internet/tls"
)

// Cloudflare issues the endpoint and peer key during enrollment. No device
// credentials or server IPs are built into the application.
type warpDevice struct {
	PrivateKey string   `json:"privateKey"`
	PeerKey    string   `json:"peerKey"`
	Endpoint   string   `json:"endpoint"`
	Addresses  []string `json:"addresses"`
}

type warpOptions struct {
	Device warpDevice `json:"device"`
}

func (d warpDevice) settings() (*masque.Warp, error) {
	bad := errors.New("invalid WARP device")
	ip, err := netip.ParseAddr(d.Endpoint)
	if err != nil || !publicIPv4(ip) || len(d.Addresses) < 1 || len(d.Addresses) > 2 {
		return nil, bad
	}
	for i, a := range d.Addresses {
		addr, e := netip.ParsePrefix(a)
		if e != nil || addr.Bits() != addr.Addr().BitLen() || addr.Addr().Is4() != (i == 0) || !addr.Addr().IsGlobalUnicast() {
			return nil, bad
		}
	}
	private, err := base64.StdEncoding.DecodeString(d.PrivateKey)
	if err != nil {
		return nil, bad
	}
	key, err := x509.ParsePKCS8PrivateKey(private)
	priv, ok := key.(*ecdsa.PrivateKey)
	if err != nil || !ok || priv.Curve != elliptic.P256() {
		return nil, bad
	}
	peer, err := base64.StdEncoding.DecodeString(d.PeerKey)
	if err != nil {
		return nil, bad
	}
	if _, err = x509.ParsePKIXPublicKey(peer); err != nil {
		return nil, bad
	}
	return &masque.Warp{PrivateKey: private, PublicKey: peer, Address: d.Addresses}, nil
}

func warpCore(o warpOptions, id int32) (*core.Config, error) {
	w, err := o.Device.settings()
	if err != nil {
		return nil, err
	}
	tls := serial.ToTypedMessage(&xt.Config{ServerName: "consumer-masque-proxy.cloudflareclient.com", NextProtocol: []string{"h3"}})
	transport := serial.ToTypedMessage(&masque.Config{Host: masque.WarpHost, Path: masque.WarpPath, Warp: w})
	stream := &internet.StreamConfig{
		ProtocolName: "masque", SecurityType: tls.Type, SecuritySettings: []*serial.TypedMessage{tls},
		TransportSettings: []*internet.TransportConfig{{ProtocolName: "masque", Settings: transport}},
		SocketSettings:    &internet.SocketConfig{Mark: id},
	}
	return singleOutbound("warp", stream, serial.ToTypedMessage(&xm.ClientConfig{
		Server:    &protocol.ServerEndpoint{Address: xn.NewIPOrDomain(xn.ParseAddress(o.Device.Endpoint)), Port: 443},
		RemoteDns: []string{"1.1.1.1", "1.0.0.1"},
	})), nil
}

func newWarp(ctx context.Context, _ adapter.Router, _ log.ContextLogger, tag string, o warpOptions) (adapter.Outbound, error) {
	id := transportID.Add(1)
	cfg, err := warpCore(o, id)
	if err != nil {
		return nil, err
	}
	d, err := dialer.New(ctx, option.DialerOptions{}, false)
	if err != nil {
		return nil, err
	}
	client, err := core.New(cfg)
	if err != nil {
		return nil, errors.New("invalid WARP configuration")
	}
	return &xrayOutbound{
		Adapter: outbound.NewAdapter("warp", tag, []string{"tcp", "udp"}, nil),
		client:  client, transportID: id,
		transport: serverDialer{net: d, addr: M.ParseSocksaddrHostPort(o.Device.Endpoint, 443), warp: true, signal: &serverSignal{}},
	}, nil
}

//go:embed payload/quic_initial_www_google_com.bin
var warpInitial []byte

// Match V2DPI's WARP-only UDP rule. The actual MASQUE datagrams and peer
// verification are handled entirely by Xray. No other route uses this socket.
func prepareWarp(ctx context.Context, packet net.PacketConn, destination net.Addr) error {
	for range 6 {
		if err := ctx.Err(); err != nil {
			return err
		}
		if _, err := packet.WriteTo(warpInitial, destination); err != nil {
			return err
		}
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-time.After(8 * time.Millisecond):
		return nil
	}
}
