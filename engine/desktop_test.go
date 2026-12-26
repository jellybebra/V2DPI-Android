package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"net"
	"slices"
	"testing"

	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/xtls/xray-core/app/proxyman"
	xn "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/proxy/vless"
	vo "github.com/xtls/xray-core/proxy/vless/outbound"
	"github.com/xtls/xray-core/transport/internet/reality"
	xt "github.com/xtls/xray-core/transport/internet/tls"
)

func testDesktopServer() serverOptions {
	var o serverOptions
	o.Server = "vpn.example.org"
	o.ServerPort = 8443
	o.UUID = "13ee6fb2-17b6-49fe-89a8-07a5f088002f"
	o.Flow = "xtls-rprx-vision"
	o.SpiderX = "/probe"
	o.TLS = &option.OutboundTLSOptions{
		Enabled: true, ServerName: "front.example.org",
		UTLS: &option.OutboundUTLSOptions{Enabled: true, Fingerprint: "chrome"},
		Reality: &option.OutboundRealityOptions{
			Enabled: true, PublicKey: base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{1}, 32)), ShortID: "ab10",
		},
	}
	return o
}

func decodeConfig[T any](t *testing.T, item *serial.TypedMessage) T {
	t.Helper()
	v, err := item.GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	return v.(T)
}

func TestDesktopServerSettings(t *testing.T) {
	o := testDesktopServer()
	cfg, err := desktopConfig(o)
	if err != nil {
		t.Fatal(err)
	}
	if len(cfg.Inbound) != 0 || len(cfg.Outbound) != 1 {
		t.Fatal("expected a single client without listeners")
	}
	ob := cfg.Outbound[0]
	server := decodeConfig[*vo.Config](t, ob.ProxySettings).Vnext
	user := decodeConfig[*vless.Account](t, server.User.Account)
	if server.Address.GetDomain() != o.Server || server.Port != 8443 || user.Id != o.UUID || user.Flow != "xtls-rprx-vision-udp443" {
		t.Fatal("wrong endpoint or Vision flow")
	}
	stream := decodeConfig[*proxyman.SenderConfig](t, ob.SenderSettings).StreamSettings
	r := decodeConfig[*reality.Config](t, stream.SecuritySettings[0])
	if r.ServerName != o.TLS.ServerName || r.SpiderX != "/probe" || r.Fingerprint != "chrome" || len(r.PublicKey) != 32 ||
		!bytes.Equal(r.ShortId, []byte{0xab, 0x10, 0, 0, 0, 0, 0, 0}) {
		t.Fatal("lost REALITY options")
	}
	client, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	if err = client.Start(); err != nil {
		t.Fatal(err)
	}
}

func TestDesktopEmbeddedECH(t *testing.T) {
	o := testDesktopServer()
	o.TLS.Reality = nil
	o.SpiderX = ""
	o.Flow = "xtls-rprx-vision-udp443"
	o.TLS.ALPN = []string{"h2", "http/1.1"}
	o.TLS.UTLS.Fingerprint = "firefox"
	// The parser checks the container. Xray's TLS implementation checks its contents.
	o.ECH = base64.StdEncoding.EncodeToString([]byte{0, 6, 0xfe, 13, 0, 2, 1, 2})
	cfg, err := desktopConfig(o)
	if err != nil {
		t.Fatal(err)
	}
	stream := decodeConfig[*proxyman.SenderConfig](t, cfg.Outbound[0].SenderSettings).StreamSettings
	tls := decodeConfig[*xt.Config](t, stream.SecuritySettings[0])
	if tls.ServerName != o.TLS.ServerName || tls.EchConfigList != o.ECH || tls.Fingerprint != "firefox" ||
		!slices.Equal(tls.NextProtocol, []string(o.TLS.ALPN)) {
		t.Fatal("lost TLS options")
	}
}

func TestDesktopRejectsInvalidSettings(t *testing.T) {
	for name, change := range map[string]func(*serverOptions){
		"noTLS":              func(o *serverOptions) { o.TLS = nil },
		"insecure":           func(o *serverOptions) { o.TLS.Insecure = true },
		"missingName":        func(o *serverOptions) { o.TLS.ServerName = "" },
		"invalidKey":         func(o *serverOptions) { o.TLS.Reality.PublicKey = "bad" },
		"longShortID":        func(o *serverOptions) { o.TLS.Reality.ShortID = "0123456789abcdef00" },
		"badShortID":         func(o *serverOptions) { o.TLS.Reality.ShortID = "gg" },
		"oddShortID":         func(o *serverOptions) { o.TLS.Reality.ShortID = "fff" },
		"path":               func(o *serverOptions) { o.SpiderX = "//another.example" },
		"missingFingerprint": func(o *serverOptions) { o.TLS.UTLS = nil },
		"unknownFingerprint": func(o *serverOptions) { o.TLS.UTLS.Fingerprint = "invalid" },
		"unexpectedSpider":   func(o *serverOptions) { o.TLS.Reality = nil },
		"conflictingECH":     func(o *serverOptions) { o.ECH = "ignored" },
		"onlineECH":          func(o *serverOptions) { o.TLS.Reality = nil; o.SpiderX = ""; o.ECH = "https://dns.example.org/" },
		"invalidECH":         func(o *serverOptions) { o.TLS.Reality = nil; o.SpiderX = ""; o.ECH = "AAAAAAAA" },
		"unknownFlow":        func(o *serverOptions) { o.Flow = "another" },
	} {
		t.Run(name, func(t *testing.T) {
			o := testDesktopServer()
			change(&o)
			if _, err := desktopConfig(o); err == nil {
				t.Fatal("invalid configuration accepted")
			}
		})
	}
}

type endpointProbe struct {
	N.Dialer
	calls  int
	target M.Socksaddr
}

func (p *endpointProbe) DialContext(_ context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	p.calls++
	p.target = to
	return nil, errors.New("unavailable")
}

func TestOnlyConfiguredEndpointCanUseProtectedDialer(t *testing.T) {
	var p endpointProbe
	var events bytes.Buffer
	sig := new(serverSignal)
	sig.start(&events)
	d := &serverDialer{net: &p, addr: M.Socksaddr{Fqdn: "vpn.example.org", Port: 8443}, signal: sig}
	ctx := context.WithValue(context.Background(), dialKey{}, d)
	addr := xn.DomainAddress("vpn.example.org")
	dest := xn.TCPDestination(addr, 8443)
	canceled, cancel := context.WithCancel(ctx)
	cancel()
	for _, tc := range []struct {
		ctx context.Context
		to  xn.Destination
	}{
		{context.Background(), dest},
		{canceled, dest},
		{ctx, xn.TCPDestination(addr, 443)},
		{ctx, xn.UDPDestination(addr, 8443)},
		{ctx, xn.TCPDestination(xn.DomainAddress("another.example.org"), 8443)},
		{ctx, xn.Destination{}},
	} {
		if _, err := (vpnDialer{}).Dial(tc.ctx, nil, tc.to, nil); err == nil {
			t.Fatal("unexpected dial")
		}
	}
	if p.calls != 0 || events.Len() != 0 {
		t.Fatal("invalid request reached the network")
	}
	if _, err := (vpnDialer{}).Dial(ctx, nil, dest, nil); err == nil || p.calls != 1 || p.target != d.addr || events.String() != "SERVER_FAILED\n" {
		t.Fatal("did not use protected endpoint")
	}
}

func TestServerStreamTracksOnlySetup(t *testing.T) {
	var events bytes.Buffer
	signal := new(serverSignal)
	signal.start(&events)
	setup := &serverStream{signal: signal}
	setup.SubmitError(context.Canceled)
	if events.Len() != 0 {
		t.Fatal("canceled stream reported an error")
	}
	setup.SubmitError(errors.New("details stay in engine"))
	ctx, cancel := context.WithCancel(context.Background())
	a, b := net.Pipe()
	defer b.Close()
	client := &serverStream{Conn: a, signal: signal, cancel: cancel}
	if events.String() != "SERVER_FAILED\n" {
		t.Fatal("recovered before actual reply")
	}
	go func() { _, _ = b.Write([]byte{1}) }()
	if n, err := client.Read(make([]byte, 1)); n != 1 || err != nil {
		t.Fatal(err)
	}
	client.SubmitError(errors.New("page closed"))
	_ = client.Close()
	if ctx.Err() == nil || events.String() != "SERVER_FAILED\nSERVER_RECOVERED\n" {
		t.Fatal("invalid connection state after reply")
	}
}
