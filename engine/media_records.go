package main

import (
	"encoding/binary"
	"strconv"
	"time"
)

// A client may legitimately pause between media requests. Once a large TLS
// application record is partly on the wire, the reader needs its remaining
// bytes before the record can be consumed. Never inspect encrypted payloads.
const (
	minMediaStream    = 64 << 10
	initialBurstEnd   = minMediaStream + maxPlaintext
	minMediaRecord    = 8 << 10
	maxWireRecord     = maxPlaintext + 2048
	partialRecordWait = reuseWait
)

type mediaRecords struct {
	header   [5]byte
	have     int
	left     int
	size     int
	seen     int
	disabled bool
}

func (r *mediaRecords) feed(p []byte) {
	if r.disabled {
		return
	}
	r.seen = min(initialBurstEnd+1, r.seen+len(p))
	for len(p) > 0 {
		if r.left > 0 {
			n := min(len(p), r.left)
			r.left -= n
			p = p[n:]
			continue
		}
		n := copy(r.header[r.have:], p)
		r.have += n
		p = p[n:]
		if r.have < len(r.header) {
			return
		}
		r.have = 0
		r.size = int(binary.BigEndian.Uint16(r.header[3:]))
		if r.header[0] < 20 || r.header[0] > 23 || r.header[1] != 3 || r.header[2] > 3 || r.size > maxWireRecord {
			r.disabled = true
			return
		}
		r.left = r.size
	}
}

func (r *mediaRecords) partial() bool {
	return !r.disabled && r.seen >= minMediaStream && r.header[0] == 23 &&
		r.size >= minMediaRecord && r.left > 0 && r.left < r.size
}

// Arm only while the consumer is asking for more data, never while it is
// busy presenting frames. Respect an existing network deadline. Any progress
// cancels this timer and a later read starts a new interval.
func (c *recordConn) waitForRecord() bool {
	w := &c.watch
	w.mu.Lock()
	defer w.mu.Unlock()
	if !w.active.Load() || w.mode != primaryMedia || !w.deadline.IsZero() {
		return false
	}
	w.firstAttempt = false
	w.deadline = time.Now().Add(partialRecordWait)
	w.timer.Reset(partialRecordWait)
	return true
}

// A boundary alone tells us nothing about whether more data is due. Only
// remember a narrow startup pattern when the *client* aborts its pending
// read after eight seconds. No timer is set on the original connection.
// The subsequent connection must reach the same KiB and trailer length.
func (c *recordConn) burstKey() string {
	r := &c.stream
	if c.retries == nil || r.disabled || r.seen < minMediaStream || r.seen > initialBurstEnd ||
		r.have != 0 || r.left != 0 || r.header[0] != 23 || r.size < 17 || r.size > 32 {
		return ""
	}
	return c.RemoteAddr().String() + "/" + strconv.Itoa(r.seen>>10) + "/" + strconv.Itoa(r.size)
}

func (c *recordConn) observeAbort(key string, start time.Time) {
	if key == "" || c.watch.active.Load() {
		return
	}
	if elapsed := time.Since(start); elapsed >= 7800*time.Millisecond && elapsed <= 8300*time.Millisecond {
		c.retries.burst.mark(key)
	}
}
