package main

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"os"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	tf "github.com/sagernet/sing-box/common/tlsfragment"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/direct"
	M "github.com/sagernet/sing/common/metadata"
)

type mobileOptions struct {
	option.DialerOptions
	YouTubeQUIC     bool     `json:"youtube_quic,omitempty"`
	YouTubeFallback []string `json:"youtube_tcp_fallback,omitempty"`
}

type mobile struct {
	adapter.Outbound
	retries     mediaRetries
	spares      map[string]string
	youtubeQUIC bool
}

func newMobile(ctx context.Context, r adapter.Router, l log.ContextLogger, tag string, o mobileOptions) (adapter.Outbound, error) {
	spares := make(map[string]string, len(o.YouTubeFallback))
	for _, primary := range o.YouTubeFallback {
		spare := mediaSpare(primary)
		if spare == "" || spares[primary] != "" {
			return nil, os.ErrInvalid
		}
		spares[primary] = spare
	}
	ob, err := direct.NewOutbound(ctx, r, l, tag, option.DirectOutboundOptions{DialerOptions: o.DialerOptions})
	if err != nil {
		return nil, err
	}
	return &mobile{Outbound: ob, spares: spares, youtubeQUIC: o.YouTubeQUIC}, nil
}

func (m *mobile) Type() string { return "mobile" }
func (m *mobile) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	dialStarted := time.Now()
	var c net.Conn
	var err error
	if spare := m.spareFor(ctx, network, to); spare != "" {
		c, err = m.dialMedia(ctx, to, M.Socksaddr{Fqdn: spare, Port: 443})
	} else {
		c, err = m.Outbound.DialContext(ctx, network, to)
	}
	if err == nil && network == "udp" && m.youtubeQUIC && mediaQUICPeer(ctx, to) {
		if err := prepareQUIC(ctx, c.Write); err != nil {
			_ = c.Close()
			return nil, err
		}
	}
	if err != nil || network != "tcp" {
		return c, err
	}
	return &recordConn{Conn: c, retries: &m.retries, dialStarted: dialStarted}, nil
}

// The first TLS record may span several TUN reads. Hold at most one plaintext
// record. After that, all bytes are relayed normally in both directions.
type recordConn struct {
	net.Conn
	readMu      sync.Mutex
	stream      mediaRecords
	writeMu     sync.Mutex
	ready       bool
	pending     []byte
	watch       startupWatch
	retries     *mediaRetries
	dialStarted time.Time
}

const (
	maxPlaintext = 1 << 14
	largeHello   = 1350
	shortDelay   = 22 * time.Millisecond
	siteChunk    = 1240
	xSitePause   = 3 * time.Millisecond
	pacedPause   = 4 * time.Millisecond
)

type pattern uint8

const (
	regular pattern = iota
	short
	site
	xSite
	pacedSite
	media
	primaryMedia
	regionalMedia
	slowGG6Media
	slowGV8SMedia
	compactMedia
)

func (p pattern) compact(helloSize int) bool {
	return helloSize < largeHello || p == compactMedia || p.regional()
}

func (p pattern) regional() bool {
	return p == regionalMedia || p == slowGG6Media || p == slowGV8SMedia
}

// Both full and compact player handshakes need their first write paced.
// Subsequent records, including the video itself, use normal TCP writes.
const (
	firstMediaRecord = 20
	nextMediaRecord  = 32
	compactRecord    = 8
	compactChunk     = 290
	minMediaHello    = 270
	mediaChunk       = 1250
	mediaPause       = 2 * time.Millisecond
	maxMediaHello    = 4096
)

var mediaName = regexp.MustCompile(`(?i)^rr?[0-9]{1,2}---sn-[a-z0-9][a-z0-9-]{0,49}[a-z0-9]\.googlevideo\.com\.?$`)

// frameHello only changes record boundaries. It never rewrites handshake data,
// reads credentials, terminates TLS or touches subsequent records.
func frameHello(data []byte) (wire []byte, mode pattern, incomplete bool) {
	if len(data) == 0 || data[0] != 22 || len(data) > 1 && data[1] != 3 ||
		len(data) > 2 && data[2] > 3 || len(data) > 5 && data[5] != 1 {
		return data, regular, false
	}
	if len(data) < 5 {
		return nil, regular, true
	}
	size := int(binary.BigEndian.Uint16(data[3:5]))
	if size < 42 || size > maxPlaintext {
		return data, regular, false
	}
	end := size + 5
	if len(data) < end {
		return nil, regular, true
	}
	name := tf.IndexTLSServerName(data[:end])
	if name == nil || name.Length < 3 || name.Length > 253 || name.Index+name.Length > end {
		return data, regular, false
	}
	labels := strings.Split(strings.TrimSuffix(name.ServerName, "."), ".")
	if len(labels) < 2 {
		return data, regular, false
	}
	// Keep the TLS record intact on these two exact hosts. A long WebView hello
	// needs just a TCP write boundary. Short hellos already work as sent.
	if strings.EqualFold(name.ServerName, "vercel.com") || strings.EqualFold(name.ServerName, "store.steampowered.com") {
		if end >= largeHello {
			return data, pacedSite, false
		}
		return data, regular, false
	}
	pos := name.Index
	prev := 5
	isMedia := end >= minMediaHello && end <= maxMediaHello && len(labels[0]) <= 63 && mediaName.MatchString(name.ServerName)
	extra := 10
	step := nextMediaRecord
	if isMedia {
		mode = media
		label := strings.ToLower(labels[0])
		number, group, _ := strings.Cut(label, "---sn-")
		switch {
		case group == "8ph2xajvh-3ggl" || group == "8ph2xajvh-3ggs":
			mode = primaryMedia
		case label == "rr1---sn-hxb54vo-3gg6":
			mode = slowGG6Media
		case label == "rr1---sn-hxb54vo-gv8s":
			mode = slowGV8SMedia
		case strings.HasPrefix(number, "rr") && (group == "hxb54vo-3gg6" || group == "hxb54vo-gv8s"):
			mode = regionalMedia
		case label == "rr1---sn-aj5goc-5x" || label == "r5---sn-aj5go5-5p" || label == "r3---sn-aj4g55-j5":
			mode = compactMedia
		}
		if mode.compact(end) {
			step = compactRecord
		}
		extra = 5 * (1 + end/step)
	}
	wire = make([]byte, 0, len(data)+extra)
	appendRecord := func(to int) {
		wire = append(wire, data[:3]...)
		wire = binary.BigEndian.AppendUint16(wire, uint16(to-prev))
		wire = append(wire, data[prev:to]...)
		prev = to
	}
	// Keep the handshake and everything after its first record byte-exact.
	if isMedia {
		for p := 5 + firstMediaRecord; p < end; p += step {
			appendRecord(p)
		}
		appendRecord(end)
		wire = append(wire, data[end:]...)
		return wire, mode, false
	}
	// Limit longer TCP pacing to the exact login hosts measured on Android.
	// Keep the site's static assets, custom domains, and video traffic separate.
	if end >= largeHello {
		switch strings.ToLower(name.ServerName) {
		case "www.instagram.com", "www.facebook.com", "m.facebook.com", "www.linkedin.com":
			mode = site
		case "x.com":
			mode = xSite
		}
		if mode == site || mode == xSite {
			appendRecord(pos + name.Length/2)
			appendRecord(end)
			return append(wire, data[end:]...), mode, false
		}
	}
	for i, label := range labels {
		if len(label) == 0 || len(label) > 63 {
			return data, regular, false
		}
		// The player API uses a service label under googleapis.com.
		if i == len(labels)-2 || (i < len(labels)-2 && strings.HasPrefix(strings.ToLower(label), "youtube")) {
			appendRecord(pos + max(1, len(label)/2))
		}
		pos += len(label) + 1
	}
	appendRecord(end)
	wire = append(wire, data[end:]...)
	if end < largeHello {
		return wire, short, false
	}
	return wire, regular, false
}

func (c *recordConn) Write(data []byte) (int, error) {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if len(data) == 0 {
		return 0, nil
	}
	if c.ready {
		c.demand(len(data))
		n, err := c.Conn.Write(data)
		if err != nil {
			c.stopWatch()
		}
		return n, err
	}
	n := len(data)
	if len(c.pending) > 0 {
		c.pending = append(c.pending, data...)
		data = c.pending
	}
	wire, mode, more := frameHello(data)
	if more {
		if c.pending == nil {
			c.pending = append([]byte(nil), data...)
		}
		return n, nil
	}
	c.ready = true
	c.pending = nil
	if mode == media || mode == primaryMedia || mode.regional() || mode == compactMedia {
		cut := mediaChunk
		if mode.compact(int(binary.BigEndian.Uint16(data[3:5])) + 5) {
			cut = compactChunk
		}
		c.startWatch(mode)
		if err := send(c.Conn, wire[:cut]); err != nil {
			c.stopWatch()
			return 0, err
		}
		time.Sleep(mediaPause)
		wire = wire[cut:]
	}
	// Short Android/Conscrypt hellos fit in one TCP segment. Only the initial
	// handshake on selected sites incurs this delay, never subsequent data.
	if mode == xSite || mode == pacedSite {
		if err := send(c.Conn, wire[:siteChunk]); err != nil {
			return 0, err
		}
		if mode == pacedSite {
			time.Sleep(pacedPause)
		} else {
			time.Sleep(xSitePause)
		}
		wire = wire[siteChunk:]
	}
	if mode == short || mode == site {
		start := 0
		cuts := []int{1, 2, 6}
		if mode == site {
			cuts = append(cuts, siteChunk)
		}
		for _, end := range cuts {
			if err := send(c.Conn, wire[start:end]); err != nil {
				return 0, err
			}
			start = end
			time.Sleep(shortDelay)
		}
		wire = wire[start:]
	}
	if err := send(c.Conn, wire); err != nil {
		c.stopWatch()
		return 0, err
	}
	return n, nil
}

func send(out io.Writer, data []byte) error {
	n, err := out.Write(data)
	if err == nil && n != len(data) {
		return io.ErrShortWrite
	}
	return err
}

func (c *recordConn) CloseWrite() error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if len(c.pending) > 0 {
		err := send(c.Conn, c.pending)
		c.pending = nil
		if err != nil {
			return err
		}
	}
	if half, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return half.CloseWrite()
	}
	return c.Close()
}
