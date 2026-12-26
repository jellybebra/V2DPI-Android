package main

import (
	"context"
	"encoding/binary"
	"io"
	"net"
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

type mobile struct{ adapter.Outbound }

func newMobile(ctx context.Context, r adapter.Router, l log.ContextLogger, tag string, o option.DirectOutboundOptions) (adapter.Outbound, error) {
	ob, err := direct.NewOutbound(ctx, r, l, tag, o)
	if err != nil {
		return nil, err
	}
	return &mobile{ob}, nil
}

func (m *mobile) Type() string { return "mobile" }
func (m *mobile) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	c, err := m.Outbound.DialContext(ctx, network, to)
	if err != nil || network != "tcp" {
		return c, err
	}
	return &recordConn{Conn: c}, nil
}

// The first TLS record may span several TUN reads. Hold at most one plaintext
// record. After that, all bytes are relayed normally in both directions.
type recordConn struct {
	net.Conn
	writeMu sync.Mutex
	ready   bool
	pending []byte
}

const (
	maxPlaintext = 1 << 14
	largeHello   = 1350
	shortDelay   = 22 * time.Millisecond
)

// frameHello only changes record boundaries. It never rewrites handshake data,
// reads credentials, terminates TLS or touches subsequent records.
func frameHello(data []byte) (wire []byte, pace bool, incomplete bool) {
	if len(data) == 0 || data[0] != 22 || len(data) > 1 && data[1] != 3 ||
		len(data) > 2 && data[2] > 3 || len(data) > 5 && data[5] != 1 {
		return data, false, false
	}
	if len(data) < 5 {
		return nil, false, true
	}
	size := int(binary.BigEndian.Uint16(data[3:5]))
	if size < 42 || size > maxPlaintext {
		return data, false, false
	}
	end := size + 5
	if len(data) < end {
		return nil, false, true
	}
	name := tf.IndexTLSServerName(data[:end])
	if name == nil || name.Length < 3 || name.Length > 253 || name.Index+name.Length > end {
		return data, false, false
	}
	labels := strings.Split(strings.TrimSuffix(name.ServerName, "."), ".")
	if len(labels) < 2 {
		return data, false, false
	}
	pos := name.Index
	prev := 5
	wire = make([]byte, 0, len(data)+10)
	appendRecord := func(to int) {
		wire = append(wire, data[:3]...)
		wire = binary.BigEndian.AppendUint16(wire, uint16(to-prev))
		wire = append(wire, data[prev:to]...)
		prev = to
	}
	for i, label := range labels {
		if len(label) == 0 || len(label) > 63 {
			return data, false, false
		}
		// The player API uses a service label under googleapis.com.
		if i == len(labels)-2 || (i < len(labels)-2 && strings.HasPrefix(strings.ToLower(label), "youtube")) {
			appendRecord(pos + max(1, len(label)/2))
		}
		pos += len(label) + 1
	}
	appendRecord(end)
	wire = append(wire, data[end:]...)
	return wire, end < largeHello, false
}

func (c *recordConn) Write(data []byte) (int, error) {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.ready || len(data) == 0 {
		return c.Conn.Write(data)
	}
	n := len(data)
	if len(c.pending) > 0 {
		data = append(c.pending, data...)
		c.pending = nil
	}
	wire, pace, more := frameHello(data)
	if more {
		c.pending = append([]byte(nil), data...)
		return n, nil
	}
	c.ready = true
	// Short Android/Conscrypt hellos fit in one TCP segment. Only the initial
	// handshake on selected sites incurs this delay, never subsequent data.
	if pace {
		start := 0
		for _, end := range []int{1, 2, 6} {
			if err := send(c.Conn, wire[start:end]); err != nil {
				return 0, err
			}
			start = end
			time.Sleep(shortDelay)
		}
		wire = wire[start:]
	}
	if err := send(c.Conn, wire); err != nil {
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
	return c.Conn.Close()
}
