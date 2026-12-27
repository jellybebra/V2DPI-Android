package main

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/tls"
	"encoding/binary"
	"io"
	"net"
	"os"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/direct"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"golang.org/x/net/websocket"
)

const (
	telegramIngress = "149.154.167.220:443"
	telegramMedia2  = "venus-1.web.telegram.org"
	telegramMedia4  = "vesta-1.web.telegram.org"
)

// The Android client opens TCP sockets to data centre IPs. A domain-only
// rule cannot match them. No local proxy port or change to Telegram settings.
type telegram struct {
	adapter.Outbound
	manager  adapter.ConnectionManager
	outputs  adapter.OutboundManager
	fallback *telegramFallback
}

type telegramOptions struct {
	Fallback string `json:"fallback,omitempty"`
}

func (s *serverSignal) newTelegram(ctx context.Context, r adapter.Router, l log.ContextLogger, tag string, o telegramOptions) (adapter.Outbound, error) {
	if o.Fallback != "" && o.Fallback != "warp" && o.Fallback != "vless" {
		return nil, os.ErrInvalid
	}
	directOut, err := direct.NewOutbound(ctx, r, l, tag, option.DirectOutboundOptions{})
	if err != nil {
		return nil, err
	}
	t := &telegram{Outbound: directOut, manager: service.FromContext[adapter.ConnectionManager](ctx)}
	if o.Fallback != "" {
		t.outputs = service.FromContext[adapter.OutboundManager](ctx)
		t.fallback = &telegramFallback{tag: o.Fallback, signal: s}
	}
	return t, nil
}

func (t *telegram) Type() string { return "telegram-ws" }

func (t *telegram) Dependencies() []string {
	if t.fallback == nil {
		return nil
	}
	return []string{t.fallback.tag}
}

func (t *telegram) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateStart && t.fallback != nil {
		tag := t.fallback.tag
		out, ok := t.outputs.Outbound(tag)
		if !ok || (out.Type() != tag && !(tag == "vless" && out.Type() == "priority")) {
			return os.ErrInvalid
		}
		t.fallback.dialer = out
	}
	return nil
}

// Telegram publishes the transport preamble format at
// https://core.telegram.org/mtproto/mtproto-transports#transport-obfuscation.
// Read only the public transport marker. Do not retain
// the preamble, modify any bytes, or parse MTProto messages.
func telegramHost(init []byte, addr string) string {
	if len(init) != 64 {
		return ""
	}
	block, err := aes.NewCipher(init[8:40])
	if err != nil {
		return ""
	}
	var header [64]byte
	cipher.NewCTR(block, init[40:56]).XORKeyStream(header[:], init)
	switch binary.LittleEndian.Uint32(header[56:60]) {
	case 0xeeeeeeee, 0xefefefef, 0xdddddddd:
	default:
		return ""
	}
	return telegramEndpoint(addr)
}

// Telegram's direct Android transport does not populate the MTProxy DC field.
// Keep bootstrap and previously issued endpoints while adding the addresses
// returned by help.getConfig (2026-12-27). Only media_only peers use -1.
// https://core.telegram.org/mtproto/transports#tls-uri-format
// Unknown destinations, including other peers on the same /24, stay direct.
func telegramEndpoint(addr string) string {
	switch addr {
	case "149.154.167.41", "149.154.167.51", "95.161.76.100":
		return "venus.web.telegram.org"
	case "149.154.167.91", "149.154.167.92":
		return "vesta.web.telegram.org"
	case "149.154.167.222", "149.154.167.223":
		return telegramMedia2
	case "149.154.165.120", "149.154.166.120":
		return telegramMedia4
	}
	return ""
}

func telegramMediaHost(host string) bool {
	return host == telegramMedia2 || host == telegramMedia4
}

func (t *telegram) NewConnection(ctx context.Context, c net.Conn, md adapter.InboundContext, close N.CloseHandlerFunc) {
	var d N.Dialer = t.Outbound
	addr := md.Destination.Addr.String()
	if md.Protocol == "tls" && md.Destination.Port == 443 && addr == "149.154.167.99" && isTelegramSite(md.Domain) {
		d = &telegramSiteDialer{t.Outbound}
	} else if t.fallback != nil && md.Protocol == "" && md.Domain == "" && t.fallback.mediaPeer(md.Destination) {
		d = &telegramDialer{Dialer: t.Outbound, fallback: t.fallback}
	} else if md.Protocol == "" && telegramEndpoint(addr) != "" &&
		c.SetReadDeadline(time.Now().Add(time.Second)) == nil {
		var init [64]byte
		n, _ := io.ReadFull(c, init[:])
		_ = c.SetReadDeadline(time.Time{})
		if n > 0 {
			c = bufio.NewCachedConn(c, buf.As(init[:n]))
			if host := telegramHost(init[:n], addr); host != "" {
				d = &telegramDialer{Dialer: t.Outbound, host: host, fallback: t.fallback}
			}
		}
	}
	t.manager.NewConnection(ctx, d, c, md, close)
}

// Limit the HTTPS fallback to the measured first-party entry points. The
// client still authenticates the original hostname and handles all TLS bytes.
func isTelegramSite(host string) bool {
	switch host {
	case "telegram.org", "t.me", "core.telegram.org":
		return true
	}
	return false
}

type telegramSiteDialer struct{ N.Dialer }

func (d *telegramSiteDialer) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	if network != "tcp" || to.String() != "149.154.167.99:443" {
		return d.Dialer.DialContext(ctx, network, to)
	}
	first, cancel := context.WithTimeout(ctx, 750*time.Millisecond)
	c, err := d.Dialer.DialContext(first, network, to)
	cancel()
	if err == nil {
		return c, nil
	}
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	return d.Dialer.DialContext(ctx, network, M.ParseSocksaddr(telegramIngress))
}

type telegramDialer struct {
	N.Dialer
	host     string
	fallback *telegramFallback
}

// Use the same first-party ingress as desktop V2DPI. The socket goes through
// VpnService.protect, and TLS must authenticate Telegram's DC hostname.
func (d *telegramDialer) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	if network == "tcp" && d.host != "" {
		route := d.fallback.fileRoute(d.host, to)
		if route != nil {
			if reason := route.recovery(); reason != "" {
				c, err := d.fallback.backup(ctx, to, reason)
				return route.track(c), err
			}
		}
		if ws, err := d.connectWS(ctx, route); err == nil {
			return ws, nil
		}
		if err := ctx.Err(); err != nil {
			return nil, err
		}
	}
	// No application bytes have been sent yet. Never replay a message on
	// another connection once the manager has begun relaying.
	if d.fallback != nil && network == "tcp" &&
		(d.fallback.mediaPeer(to) || (telegramPort(to.Port) && d.host != "" && telegramEndpoint(to.Addr.String()) == d.host)) {
		return d.fallback.dial(ctx, d.Dialer, to)
	}
	return d.Dialer.DialContext(ctx, network, to)
}

func (d *telegramDialer) connectWS(ctx context.Context, route *telegramFileRoute) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(ctx, 3500*time.Millisecond)
	defer cancel()
	cfg, err := websocket.NewConfig("wss://"+d.host+"/apiws", "https://web.telegram.org")
	if err != nil {
		return nil, err
	}
	cfg.Protocol = []string{"binary"}
	raw, err := d.Dialer.DialContext(ctx, "tcp", M.ParseSocksaddr(telegramIngress))
	if err != nil {
		return nil, err
	}
	tc := &tls.Config{ServerName: d.host, MinVersion: tls.VersionTLS12}
	if route != nil {
		file, err := openTelegramFile(ctx, raw, tc, route)
		if err != nil {
			return nil, err
		}
		return &telegramStream{Conn: file, raw: file, media: true}, nil
	}
	return upgradeTelegram(ctx, raw, cfg, tc)
}

func upgradeTelegram(ctx context.Context, raw net.Conn, cfg *websocket.Config, tc *tls.Config) (net.Conn, error) {
	stop := context.AfterFunc(ctx, func() { raw.Close() })
	deadline, _ := ctx.Deadline()
	if err := raw.SetDeadline(deadline); err != nil {
		stop()
		raw.Close()
		return nil, err
	}
	secure := tls.Client(raw, tc)
	stream, err := websocket.NewClient(cfg, secure)
	if !stop() {
		return nil, ctx.Err()
	}
	if err != nil {
		raw.Close()
		return nil, err
	}
	if err = raw.SetDeadline(time.Time{}); err != nil {
		raw.Close()
		return nil, err
	}
	stream.PayloadType = websocket.BinaryFrame
	return &telegramStream{Conn: stream, raw: raw, media: telegramMediaHost(tc.ServerName)}, nil
}

// Disconnect immediately on network handover, including a stalled writer.
type telegramStream struct {
	net.Conn
	raw     net.Conn
	writeMu sync.Mutex
	started bool
	media   bool
}

func (c *telegramStream) Close() error { return c.raw.Close() }

// The native client batches many file requests in one write. Sending just
// the first 128 bytes separately left the rest of the batch in one large
// frame. Keep the 64-byte preamble intact and bound every frame of a media
// request batch. Chat framing, incoming files and other transports are unchanged.
func (c *telegramStream) Write(p []byte) (int, error) {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	sent := 0
	for sent < len(p) {
		size := len(p) - sent
		switch {
		case !c.started:
			c.started = true
			size = min(64, size)
		case c.media && len(p) > 128 && len(p) <= 32<<10:
			size = min(128, size)
		case sent == 0 && size > 80 && size <= 2048:
			size = min(128, size/2)
		}
		n, err := c.Conn.Write(p[sent : sent+size])
		sent += n
		if err != nil {
			return sent, err
		}
		if n != size {
			return sent, io.ErrShortWrite
		}
	}
	return sent, nil
}
