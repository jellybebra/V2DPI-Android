package main

import (
	"bytes"
	"encoding/binary"
	"io"
	"net"
	"testing"
	"testing/synctest"
	"time"
)

// Synthetic records with arbitrary lengths. No media or handshake keys.
func fixtureRecord(size int) []byte {
	r := make([]byte, 5+size)
	r[0], r[1], r[2] = 23, 3, 3
	binary.BigEndian.PutUint16(r[3:5], uint16(size))
	return r
}

func TestRecordTracking(t *testing.T) {
	chunk := fixtureRecord(16401)
	prefix := bytes.Repeat(chunk, 4)
	for _, n := range []int{1, 2, 4, 5, 97, 1430, 32768, 100000} {
		var r mediaRecords
		data := append(bytes.Clone(prefix), chunk[:len(chunk)-8240]...)
		for len(data) > 0 {
			m := min(n, len(data))
			r.feed(data[:m])
			data = data[m:]
		}
		if r.left != 8240 || !r.partial() {
			t.Fatalf("chunk size %d: %+v", n, r)
		}
		r.feed(chunk[len(chunk)-8240:])
		if r.partial() || r.left != 0 {
			t.Fatal("complete record left a timer armed")
		}
	}
	for _, part := range [][]byte{nil, chunk[:2], chunk[:4], chunk[:5], chunk, fixtureRecord(17)[:10], {21, 3, 3, 0x40, 0, 1}, {23, 3, 3, 0x48, 1, 1}, {1, 1, 1, 1, 1, 1}} {
		var r mediaRecords
		r.feed(prefix)
		r.feed(part)
		if r.partial() {
			t.Fatalf("unexpected timeout for %d bytes: %+v", len(part), r)
		}
	}
	var r mediaRecords
	r.feed(chunk[:100])
	if r.partial() {
		t.Fatal("still at startup")
	}
	r.feed(chunk[100:])
	r.feed([]byte{23, 3, 3, 0xff, 0xff})
	r.feed(prefix)
	r.feed(chunk[:100])
	if !r.disabled || r.partial() {
		t.Fatal("invalid framing must disable tracking")
	}
}

func recordPair(t *testing.T, mode pattern) (*recordConn, net.Conn) {
	t.Helper()
	local, peer := net.Pipe()
	c := &recordConn{Conn: local, retries: &mediaRetries{}, ready: true}
	if mode != regular {
		c.startWatch(mode)
	}
	return c, peer
}
func readRecordBytes(t *testing.T, c *recordConn, peer net.Conn, data []byte) {
	t.Helper()
	go func() { _, _ = peer.Write(data) }()
	buf := make([]byte, len(data))
	if _, err := io.ReadFull(c, buf); err != nil || !bytes.Equal(buf, data) {
		t.Fatalf("read: %v", err)
	}
}
func readAgain(c *recordConn) <-chan error {
	result := make(chan error, 1)
	go func() { _, err := c.Read(make([]byte, 32768)); result <- err }()
	synctest.Wait()
	return result
}

func TestMissingMediaRecordClosesOnlyBlockedRead(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		c, p := recordPair(t, primaryMedia)
		defer p.Close()
		defer c.Close()
		chunk := fixtureRecord(16401)
		readRecordBytes(t, c, p, bytes.Repeat(chunk, 4))
		readRecordBytes(t, c, p, chunk[:len(chunk)-8240])
		time.Sleep(time.Minute) // Backpressure in the consumer is normal.
		if !c.watch.active.Load() || !c.watch.deadline.IsZero() {
			t.Fatal("closed between reads")
		}
		result := readAgain(c)
		time.Sleep(partialRecordWait - time.Millisecond)
		synctest.Wait()
		select {
		case <-result:
			t.Fatal("incomplete record timed out early")
		default:
		}
		time.Sleep(time.Millisecond)
		synctest.Wait()
		if err := <-result; err == nil {
			t.Fatal("stalled read was not interrupted")
		}
		if c.watch.active.Load() || c.retries.primary.take("pipe") {
			t.Fatal("misclassified as a startup failure")
		}
	})
}

func TestMediaRecordProgressAndBoundaries(t *testing.T) {
	for _, mode := range []pattern{media, primaryMedia, regular, regionalMedia, slowGG6Media, slowGV8SMedia, compactMedia} {
		synctest.Test(t, func(t *testing.T) {
			c, p := recordPair(t, mode)
			defer p.Close()
			defer c.Close()
			chunk := fixtureRecord(16401)
			readRecordBytes(t, c, p, bytes.Repeat(chunk, 4))
			result := readAgain(c)
			time.Sleep(time.Minute)
			synctest.Wait()
			select {
			case <-result:
				t.Fatal("closed between records")
			default:
			}
			if _, err := p.Write(chunk[:150]); err != nil {
				t.Fatal(err)
			}
			if err := <-result; err != nil {
				t.Fatal(err)
			}
			for _, part := range [][]byte{chunk[150:151], chunk[151:]} {
				result = readAgain(c)
				if mode != primaryMedia {
					time.Sleep(time.Minute)
				} else {
					time.Sleep(partialRecordWait - time.Millisecond)
				}
				if _, err := p.Write(part); err != nil {
					t.Fatal(err)
				}
				if err := <-result; err != nil {
					t.Fatal(err)
				}
			}
			result = readAgain(c)
			time.Sleep(time.Minute)
			synctest.Wait()
			select {
			case <-result:
				t.Fatal("a completed record must disarm the timer")
			default:
			}
			c.Close()
			if err := <-result; err == nil {
				t.Fatal("read remained blocked")
			}
		})
	}
}

func TestMediaRecordRespectsExistingWait(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		c, p := recordPair(t, primaryMedia)
		defer p.Close()
		defer c.Close()
		chunk := fixtureRecord(16401)
		readRecordBytes(t, c, p, bytes.Repeat(chunk, 4))
		readRecordBytes(t, c, p, chunk[:150])
		c.demand(2900)
		first := c.watch.deadline
		if got := time.Until(first); got != reuseWait {
			t.Fatalf("unexpected reuse deadline %v", got)
		}
		time.Sleep(2 * time.Second)
		result := readAgain(c)
		if first != c.watch.deadline {
			t.Fatal("replaced existing request deadline")
		}
		time.Sleep(time.Until(first))
		synctest.Wait()
		if err := <-result; err == nil {
			t.Fatal("read did not expire")
		}
	})
}

// Exercise the actual order used by the VPN. The downstream reader is
// already blocked when the first client write identifies the media server.
func TestMediaRecordSelectionOnFirstWrite(t *testing.T) {
	for _, test := range []struct {
		host  string
		guard bool
	}{
		{"rr6---sn-8ph2xajvh-3ggl.googlevideo.com", true},
		{"rr1---sn-8ph2xajvh-3ggs.googlevideo.com", true},
		{"rr1---sn-hxb54vo-3gg6.googlevideo.com", false},
		{"rr6---sn-8ph2xajvh-3ggl.googlevideo.com.example.org", false},
	} {
		t.Run(test.host, func(t *testing.T) {
			hello := firstHello(t, test.host, false)
			wire, _, _ := frameHello(hello)
			synctest.Test(t, func(t *testing.T) {
				local, peer := net.Pipe()
				defer peer.Close()
				c := &recordConn{Conn: local, retries: &mediaRetries{}}
				defer c.Close()
				record := fixtureRecord(16401)
				data := append(bytes.Repeat(record, 4), record[:len(record)-8240]...)
				read := make(chan error, 1)
				got := make([]byte, len(data))
				go func() { _, err := io.ReadFull(c, got); read <- err }()
				synctest.Wait()
				go func() { _, _ = io.CopyN(io.Discard, peer, int64(len(wire))) }()
				if n, err := c.Write(hello); n != len(hello) || err != nil {
					t.Fatalf("client hello: %d bytes, %v", n, err)
				}
				if _, err := peer.Write(data); err != nil {
					t.Fatal(err)
				}
				if err := <-read; err != nil || !bytes.Equal(got, data) {
					t.Fatalf("server data changed: %v", err)
				}
				result := readAgain(c)
				time.Sleep(partialRecordWait + time.Millisecond)
				synctest.Wait()
				if test.guard {
					select {
					case err := <-result:
						if err == nil {
							t.Fatal("expected expired read")
						}
					default:
						t.Fatal("primary stalled read remained open")
					}
				} else {
					if _, err := peer.Write(record[len(record)-8240:]); err != nil {
						t.Fatal(err)
					}
					if err := <-result; err != nil {
						t.Fatal(err)
					}
				}
			})
		})
	}
}
