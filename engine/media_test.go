package main

import (
	"bytes"
	"crypto/tls"
	"encoding/binary"
	"io"
	"net"
	"strings"
	"testing"
	"testing/synctest"
	"time"
)

const mediaHost = "rr1---sn-example-xyz.googlevideo.com"

func firstHello(t *testing.T, name string, compact bool) []byte {
	t.Helper()
	cfg := &tls.Config{ServerName: name, NextProtos: []string{"h2", "http/1.1"}}
	if compact {
		cfg.CurvePreferences = []tls.CurveID{tls.X25519}
	}
	dst := &capture{}
	_ = tls.Client(dst, cfg).Handshake()
	b := dst.buf.Bytes()
	if len(b) < 6 || int(binary.BigEndian.Uint16(b[3:5])) != len(b)-5 {
		t.Fatal("missing client hello")
	}
	return b
}

func TestMediaScope(t *testing.T) {
	for _, host := range []string{mediaHost, "r12---sn-test.googlevideo.com", strings.ToUpper(mediaHost) + "."} {
		if !mediaName.MatchString(host) {
			t.Errorf("missed %s", host)
		}
	}
	for _, host := range []string{
		"redirector.googlevideo.com", "googlevideo.com", "rr---sn-example.googlevideo.com",
		mediaHost + ".example.org", "rr1---sn-example.googlevideo.com.foo",
		"x." + mediaHost, "rr1---sn-a.b.googlevideo.com", "rr1---sn-#abc.googlevideo.com",
		"rr1---sn-.googlevideo.com", "rr1---sn-example-.googlevideo.com", "youtubei.googleapis.com",
	} {
		if mediaName.MatchString(host) {
			t.Errorf("unexpected media match for %s", host)
		}
	}
	for _, test := range []struct {
		host     string
		compact  bool
		expected pattern
	}{
		{mediaHost, false, media}, {mediaHost, true, media},
		{"rr8---sn-8ph2xajvh-3ggl.googlevideo.com", false, primaryMedia},
		{"RR1---sn-8ph2xajvh-3ggs.googlevideo.com.", true, primaryMedia},
		{"RR99---sn-HXB54VO-3GG6.googlevideo.com.", true, regionalMedia},
		{"RR1---sn-HXB54VO-3GG6.googlevideo.com.", true, slowGG6Media},
		{"rr2---sn-hxb54vo-3gg6.googlevideo.com", false, regionalMedia},
		{"r1---sn-hxb54vo-3gg6.googlevideo.com", true, media},
		{"rr2---sn-hxb54vo-gv8s.googlevideo.com", false, regionalMedia},
		{"rr1---sn-hxb54vo-gv8s.googlevideo.com", false, slowGV8SMedia},
		{"r1---sn-hxb54vo-gv8s.googlevideo.com", false, media},
		{"r2---sn-hxb54vo-gv8s.googlevideo.com", false, media},
		{"rr1---sn-hxb54vo-3gg6x.googlevideo.com", false, media},
		{"rr100---sn-hxb54vo-3gg6.googlevideo.com", false, regular},
		{"rr1---sn-aj5goc-5x.googlevideo.com", false, compactMedia},
		{"r5---sn-aj5go5-5p.googlevideo.com", true, compactMedia},
		{"R3---sn-AJ4G55-J5.googlevideo.com.", false, compactMedia},
		{"rr2---sn-aj5goc-5x.googlevideo.com", false, media},
		{"rr5---sn-aj5go5-5p.googlevideo.com", false, media},
		{"r3---sn-aj4g55-j5.googlevideo.com.example.org", false, regular},
		{"rr1---sn-8ph2xajvh-3gglx.googlevideo.com", false, media}, {"redirector.googlevideo.com", false, regular},
		{mediaHost + ".example.org", false, regular}, {"www.youtube.com", true, short},
	} {
		b := firstHello(t, test.host, test.compact)
		_, mode, more := frameHello(b)
		if more || mode != test.expected {
			t.Fatalf("%s, short %v: mode %d, more %v", test.host, test.compact, mode, more)
		}
	}
}

func TestMediaPreservesHandshakeAcrossWrites(t *testing.T) {
	for _, test := range []struct {
		title, host string
		short       bool
		mode        pattern
		step, cut   int
	}{
		{"full", mediaHost, false, media, nextMediaRecord, mediaChunk},
		{"compact", mediaHost, true, media, compactRecord, compactChunk},
		{"regional", "rr1---sn-hxb54vo-3gg6.googlevideo.com", false, slowGG6Media, compactRecord, compactChunk},
		{"backup", "rr1---sn-aj5goc-5x.googlevideo.com", false, compactMedia, compactRecord, compactChunk},
	} {
		t.Run(test.title, func(t *testing.T) {
			b := firstHello(t, test.host, test.short)
			for i := 1; i < len(b); i++ {
				if _, _, more := frameHello(b[:i]); !more {
					t.Fatalf("prefix %d accepted too early", i)
				}
			}
			tail := []byte{20, 3, 3, 0, 1, 1, 23, 3, 3, 0, 3, 9, 8, 7}
			out := &siteCapture{Conn: &capture{}}
			c := &recordConn{Conn: out}
			defer c.Close()
			parts := [][]byte{b[:1], b[1:4], b[4:113], append(bytes.Clone(b[113:]), tail...)}
			for _, part := range parts {
				if n, err := c.Write(part); n != len(part) || err != nil {
					t.Fatalf("write: %d / %d, %v", n, len(part), err)
				}
			}
			if !c.watch.active.Load() || c.watch.mode != test.mode {
				t.Fatalf("watch mode %d, want %d", c.watch.mode, test.mode)
			}
			if len(out.ends) != 2 || out.ends[0] != test.cut {
				t.Fatalf("write boundaries %v, want first cut at %d", out.ends, test.cut)
			}
			wire := out.wire.Bytes()
			if !bytes.HasSuffix(wire, tail) {
				t.Fatal("following records were modified")
			}
			wire = wire[:len(wire)-len(tail)]
			var plain []byte
			for len(wire) > 0 {
				if len(wire) < 5 || !bytes.Equal(wire[:3], b[:3]) {
					t.Fatal("bad header")
				}
				n := int(binary.BigEndian.Uint16(wire[3:5]))
				want := test.step
				if len(plain) == 0 {
					want = firstMediaRecord
				}
				if n < 1 || n > len(wire)-5 || n != min(want, len(b)-5-len(plain)) {
					t.Fatalf("bad record size %d", n)
				}
				plain = append(plain, wire[5:5+n]...)
				wire = wire[5+n:]
			}
			if !bytes.Equal(plain, b[5:]) {
				t.Fatal("changed handshake bytes")
			}
			// A client that has already split the hello across TLS records must
			// retain its own framing. Only TUN write boundaries are reassembled.
			truncated := bytes.Clone(b[:len(b)-1])
			binary.BigEndian.PutUint16(truncated[3:5], uint16(len(truncated)-5))
			actual, mode, more := frameHello(truncated)
			if mode != regular || more || !bytes.Equal(actual, truncated) {
				t.Fatal("incomplete TLS message modified")
			}
		})
	}
}

func TestRegionalFirstResponseDeadline(t *testing.T) {
	for _, test := range []struct {
		name string
		mode pattern
		size int
		wait time.Duration
	}{
		{"regional video", regionalMedia, reuseRequestBytes, remoteReuseWait},
		{"small regional request", regionalMedia, reuseRequestBytes - 1, remoteWait},
		{"regular video", media, reuseRequestBytes, remoteWait},
		{"compact backup", compactMedia, reuseRequestBytes, remoteWait},
	} {
		t.Run(test.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				local, peer := net.Pipe()
				defer peer.Close()
				c := &recordConn{Conn: local, ready: true}
				defer c.Close()
				c.startWatch(test.mode)
				reply := func() {
					go func() { _, _ = peer.Write([]byte("reply")) }()
					if _, err := io.ReadFull(c, make([]byte, 5)); err != nil {
						t.Fatal(err)
					}
				}
				reply()
				c.demand(test.size)
				time.Sleep(test.wait - time.Millisecond)
				reply() // A late first response must cancel the pending timer.
				time.Sleep(test.wait)
				c.demand(test.size)
				time.Sleep(test.wait - time.Millisecond)
				c.demand(test.size)
				if err := peer.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
					t.Fatal("connection closed before deadline")
				}
				time.Sleep(time.Millisecond)
				synctest.Wait()
				if peer.SetReadDeadline(time.Now().Add(time.Second)) == nil {
					t.Fatal("additional request extended the deadline")
				}
			})
		})
	}
}

func TestStartupWatch(t *testing.T) {
	for _, test := range []struct {
		name     string
		incoming int
		outgoing int
		reply    int
		idle     time.Duration
		expires  bool
	}{
		{"silent handshake", 0, 0, 0, 0, true},
		{"idle preconnect", 5000, 0, 0, 0, false},
		{"small control frame", 5000, 64, 0, 0, false},
		{"pending request", 5000, 4000, 0, 0, true},
		{"resumed session", 203, 4000, 0, 0, true},
		{"first response", 5000, 4000, 100, 0, false},
		{"existing stream", startupBytes, 4000, 0, 0, true},
		{"steady download", startupBytes, 4000, 125, 0, false},
		{"short write after startup", startupBytes, 1199, 0, 0, false},
		{"idle connection", startupBytes, 0, 0, time.Minute, false},
		{"late request", 5000, 4000, 0, time.Minute, true},
	} {
		t.Run(test.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				local, peer := net.Pipe()
				defer peer.Close()
				c := &recordConn{Conn: local, ready: true}
				defer c.Close()
				c.startWatch(media)
				receive := func(n int) {
					if n == 0 {
						return
					}
					go func() { _, _ = peer.Write(make([]byte, n)) }()
					if _, err := io.ReadFull(c, make([]byte, n)); err != nil {
						t.Fatal(err)
					}
				}
				receive(test.incoming)
				time.Sleep(test.idle)
				if n := test.outgoing; n != 0 {
					go func() { _, _ = io.CopyN(io.Discard, peer, int64(n)) }()
					if wrote, err := c.Write(make([]byte, n)); err != nil || wrote != n {
						t.Fatalf("sent %d: %v", wrote, err)
					}
				}
				receive(test.reply)
				time.Sleep(remoteReuseWait + time.Second)
				synctest.Wait()
				closed := peer.SetReadDeadline(time.Now().Add(time.Second)) != nil
				if closed != test.expires {
					t.Fatalf("closed %v, want %v", closed, test.expires)
				}
			})
		})
	}
}

func TestRetrySlot(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var slot retrySlot
		slot.mark("one:443")
		if slot.take("two:443") || !slot.take("one:443") || slot.take("one:443") {
			t.Fatal("retry must only match the same endpoint once")
		}
		slot.mark("one:443")
		time.Sleep(retryWindow - time.Millisecond)
		slot.mark("two:443")
		time.Sleep(time.Second)
		if slot.take("one:443") || !slot.take("two:443") {
			t.Fatal("old expiry removed a newer entry")
		}
		slot.mark("three:443")
		time.Sleep(retryWindow)
		synctest.Wait()
		if slot.take("three:443") || slot.endpoint != "" {
			t.Fatal("stale endpoint was retained")
		}
	})
}

func TestPrimaryTimeouts(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var history mediaRetries
		for _, delay := range []time.Duration{firstWait, retryWait, firstWait} {
			local, peer := net.Pipe()
			c := &recordConn{Conn: local, ready: true, retries: &history}
			c.startWatch(primaryMedia)
			go func() { _, _ = peer.Write([]byte("reply")) }()
			if _, err := io.ReadFull(c, make([]byte, 5)); err != nil {
				t.Fatal(err)
			}
			c.demand(requestBytes)
			time.Sleep(delay - time.Millisecond)
			c.demand(requestBytes)
			if err := peer.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
				t.Fatal("closed early")
			}
			time.Sleep(time.Millisecond)
			synctest.Wait()
			if peer.SetReadDeadline(time.Now().Add(time.Second)) == nil {
				t.Fatal("client traffic extended the time limit")
			}
			c.Close()
			peer.Close()
		}
		time.Sleep(retryWindow)
	})
}

func TestPrimaryLateFirstReplyKeepsStreamOpen(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		local, peer := net.Pipe()
		defer peer.Close()
		var slot mediaRetries
		c := &recordConn{Conn: local, ready: true, retries: &slot}
		defer c.Close()
		c.startWatch(primaryMedia)
		reply := func() {
			go func() { _, _ = peer.Write([]byte("reply")) }()
			if _, err := io.ReadFull(c, make([]byte, 5)); err != nil {
				t.Fatal(err)
			}
		}
		reply()
		c.demand(requestBytes)
		// 0.1.4 closed this socket at 470 ms, before the edge started sending.
		time.Sleep(1658 * time.Millisecond)
		reply()
		time.Sleep(3 * time.Second)
		synctest.Wait()
		if slot.primary.take(c.RemoteAddr().String()) {
			t.Fatal("healthy connection marked as failed")
		}
		reply()
	})
}

// A reply inside the short retry window must cancel the timeout. The next
// independent connection to that endpoint still gets a full first attempt.
func TestPrimaryRetryCanRecover(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var slot mediaRetries
		for attempt, replyAt := range []time.Duration{0, 300 * time.Millisecond, 1723 * time.Millisecond} {
			local, peer := net.Pipe()
			c := &recordConn{Conn: local, ready: true, retries: &slot}
			c.startWatch(primaryMedia)
			readReply := func() {
				go func() { _, _ = peer.Write([]byte("reply")) }()
				if _, err := io.ReadFull(c, make([]byte, 5)); err != nil {
					t.Fatalf("attempt %d failed at %v: %v", attempt, replyAt, err)
				}
			}
			readReply()
			c.demand(requestBytes)
			if attempt == 0 {
				time.Sleep(firstWait)
				synctest.Wait()
				if peer.SetReadDeadline(time.Now().Add(time.Second)) == nil {
					t.Fatal("silent first attempt did not close")
				}
			} else {
				time.Sleep(replyAt)
				readReply()
				time.Sleep(firstWait)
				synctest.Wait()
				readReply()
			}
			c.Close()
			peer.Close()
		}
		time.Sleep(retryWindow)
	})
}

func TestRepeatedRegionalTimeout(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var history mediaRetries
		// Model the player retrying the same connection shortly after a
		// 4.2s timeout. An open stream and other regional names stay unchanged.
		for _, tc := range []struct {
			mode     pattern
			received int
			wait     time.Duration
			reply    bool
		}{
			{slowGG6Media, 4876, remoteReuseWait, false},
			{slowGV8SMedia, 203, remoteReuseWait, true},
			{regionalMedia, 4876, remoteReuseWait, true},
			{slowGG6Media, startupBytes, remoteReuseWait, true},
			{slowGG6Media, 4876, remoteWait, true},
			{slowGG6Media, 4876, remoteReuseWait, true},
			{slowGV8SMedia, 203, remoteReuseWait, false},
			{slowGG6Media, 4876, remoteReuseWait, true},
			{slowGV8SMedia, 203, remoteWait, true},
		} {
			local, peer := net.Pipe()
			c := &recordConn{Conn: local, ready: true, retries: &history}
			c.dialStarted = time.Now()
			c.startWatch(tc.mode)
			receive := func(n int) {
				go func() { _, _ = peer.Write(make([]byte, n)) }()
				if _, err := io.ReadFull(c, make([]byte, n)); err != nil {
					t.Fatal(err)
				}
			}
			receive(tc.received)
			c.demand(2900)
			if got := time.Until(c.watch.deadline); got != tc.wait {
				t.Fatalf("mode %d: got %v, want %v", tc.mode, got, tc.wait)
			}
			if tc.reply {
				receive(500)
				if !c.watch.deadline.IsZero() {
					t.Fatal("timer stayed armed after a reply")
				}
				if tc.wait == remoteWait {
					// A concurrent timeout on another connection must not
					// shorten the next wait on a connection that replied.
					history.slot(tc.mode).mark(local.RemoteAddr().String())
					c.demand(2900)
					if time.Until(c.watch.deadline) != remoteReuseWait || !history.slot(tc.mode).take(local.RemoteAddr().String()) {
						t.Fatal("reply did not protect the rest of the stream")
					}
					receive(7200)
				}
			} else {
				time.Sleep(tc.wait)
				synctest.Wait()
				if c.watch.active.Load() || history.primary.take(local.RemoteAddr().String()) {
					t.Fatal("bad timeout or polluted primary slot")
				}
				time.Sleep(520 * time.Millisecond)
			}
			c.Close()
			peer.Close()
		}
	})
}

func TestRegionalPreconnectCannotTakeRetry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var history mediaRetries
		// Both existing and in-flight sockets predate the first timeout.
		// The latter starts its watch only after the timeout.
		begun := time.Now()
		open := func(start time.Time) *recordConn {
			local, peer := net.Pipe()
			t.Cleanup(func() { peer.Close() })
			c := &recordConn{Conn: local, retries: &history, dialStarted: start}
			t.Cleanup(func() { c.Close() })
			c.startWatch(slowGG6Media)
			go func() { _, _ = peer.Write([]byte("hello")) }()
			if _, err := io.ReadFull(c, make([]byte, 5)); err != nil {
				t.Fatal(err)
			}
			return c
		}
		pending := open(begun)
		time.Sleep(time.Second)
		history.rr1GG6.mark(pending.RemoteAddr().String())
		time.Sleep(500 * time.Millisecond)
		slowDial := open(begun)
		fresh := open(time.Now())
		for _, c := range []*recordConn{pending, slowDial, fresh} {
			c.demand(2900)
			want := remoteReuseWait
			if c == fresh {
				want = remoteWait
			}
			if got := time.Until(c.watch.deadline); got != want {
				t.Fatalf("wait %v, want %v", got, want)
			}
		}
		if history.rr1GG6.take(pending.RemoteAddr().String()) {
			t.Fatal("unconsumed retry")
		}
	})
}
