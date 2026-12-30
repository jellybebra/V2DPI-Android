package main

import (
	"testing"
	"testing/synctest"
	"time"
)

func startupBurst(target, last int) []byte {
	var data []byte
	for target-len(data)-last-10 > 16401 {
		data = append(data, fixtureRecord(16401)...)
	}
	data = append(data, fixtureRecord(target-len(data)-last-10)...)
	return append(data, fixtureRecord(last)...)
}

func TestRepeatedStartupBurst(t *testing.T) {
	for _, tc := range []struct {
		name                  string
		duration, after       time.Duration
		size, last            int
		parallel, remote, cut bool
	}{
		{"second stalled response", 8002 * time.Millisecond, time.Second, 67665, 19, false, false, true},
		{"different content length", 8 * time.Second, time.Second, 69412, 19, false, false, false},
		{"different trailer", 8 * time.Second, time.Second, 67665, 22, false, false, false},
		{"preconnect", 8 * time.Second, time.Second, 67665, 19, true, false, false},
		{"normal pause", 3500 * time.Millisecond, time.Second, 67665, 19, false, false, false},
		{"user pause", 20 * time.Second, time.Second, 67665, 19, false, false, false},
		{"expired", 8 * time.Second, 5 * time.Second, 67665, 19, false, false, false},
		{"server ended", 8 * time.Second, time.Second, 67665, 19, false, true, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				var slots mediaRetries
				c, p := recordPair(t, primaryMedia)
				c.retries = &slots
				before := time.Now()
				readRecordBytes(t, c, p, startupBurst(67660, 19))
				done := readAgain(c)
				time.Sleep(tc.duration)
				synctest.Wait()
				if !c.watch.active.Load() {
					t.Fatal("closed first response at a complete record")
				}
				if tc.remote {
					p.Close()
				} else {
					c.Close()
				}
				if <-done == nil {
					t.Fatal("expected blocked read to end")
				}
				p.Close()
				c.Close()
				time.Sleep(tc.after)
				for i := 0; i < 2; i++ {
					c, p = recordPair(t, primaryMedia)
					c.retries = &slots
					c.dialStarted = time.Now()
					if tc.parallel {
						c.dialStarted = before
					}
					readRecordBytes(t, c, p, startupBurst(tc.size, tc.last))
					result := readAgain(c)
					time.Sleep(reuseWait + time.Millisecond)
					synctest.Wait()
					if !c.watch.active.Load() != (i == 0 && tc.cut) {
						t.Fatalf("dial %d unexpected timer", i)
					}
					c.Close()
					p.Close()
					if <-result == nil {
						t.Fatal("expected end of read")
					}
				}
			})
		})
	}
}

// A reply during the short retry consumes the hint. The following healthy
// pause must be unbounded even if the trailers still fall into the same KiB.
func TestBurstProgressCancelsRetry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		c, peer := recordPair(t, primaryMedia)
		defer peer.Close()
		defer c.Close()
		c.retries.burst.mark("pipe/66/19")
		time.Sleep(time.Millisecond)
		c.dialStarted = time.Now()
		readRecordBytes(t, c, peer, startupBurst(67665, 19))
		result := readAgain(c)
		if c.watch.deadline.IsZero() {
			t.Fatal("expected a pending retry")
		}
		time.Sleep(reuseWait - time.Millisecond)
		if _, err := peer.Write(fixtureRecord(19)); err != nil {
			t.Fatal(err)
		}
		if err := <-result; err != nil {
			t.Fatal(err)
		}
		result = readAgain(c)
		time.Sleep(time.Minute)
		synctest.Wait()
		if !c.watch.active.Load() || !c.watch.deadline.IsZero() {
			t.Fatal("retry survived progress")
		}
		c.Close()
		if err := <-result; err == nil {
			t.Fatal("read remained blocked")
		}
	})
}

func TestBurstHintRemainsSpecific(t *testing.T) {
	for _, tc := range []struct {
		name, key string
		mode      pattern
		size      int
	}{
		{"another endpoint", "elsewhere/66/19", primaryMedia, 67665},
		{"regional cache", "pipe/66/19", regionalMedia, 67665},
		{"generic cache", "pipe/66/19", media, 67665},
		{"before startup range", "pipe/63/19", primaryMedia, minMediaStream - 1},
		{"past startup range", "pipe/80/19", primaryMedia, initialBurstEnd + 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				c, peer := recordPair(t, tc.mode)
				defer peer.Close()
				defer c.Close()
				c.retries.burst.mark(tc.key)
				c.dialStarted = time.Now()
				readRecordBytes(t, c, peer, startupBurst(tc.size, 19))
				done := readAgain(c)
				time.Sleep(reuseWait + time.Millisecond)
				synctest.Wait()
				if !c.watch.active.Load() || !c.retries.burst.take(tc.key) {
					t.Fatal("unrelated connection used the pending retry")
				}
				c.Close()
				<-done
			})
		})
	}
}
