package main

import (
	"sync"
	"sync/atomic"
	"time"
)

// Bound silence after an explicit request, not the age of a video or the
// interval between requests. The player controls all retries and quality.
const (
	helloWait       = 950 * time.Millisecond
	firstWait       = 1950 * time.Millisecond
	retryWait       = 330 * time.Millisecond
	remoteWait      = 1700 * time.Millisecond
	reuseWait       = 2300 * time.Millisecond
	remoteReuseWait = 4200 * time.Millisecond
	retryWindow     = 4 * time.Second

	requestBytes      = 512
	reuseRequestBytes = 1200
	startupBytes      = 16 << 10
)

// A healthy first response can take more than a second. Only shorten
// one retry to an endpoint that already exhausted the full first wait.
// Only one endpoint is held per slot. It expires even if the player
// does not reconnect. No URL, activity log or per-video state.
type retrySlot struct {
	mu       sync.Mutex
	endpoint string
	marked   time.Time
	timer    *time.Timer
}

func (s *retrySlot) mark(endpoint string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.endpoint = endpoint
	s.marked = time.Now()
	if s.timer == nil {
		s.timer = time.AfterFunc(retryWindow, func() {
			s.mu.Lock()
			defer s.mu.Unlock()
			if time.Since(s.marked) >= retryWindow {
				s.endpoint = ""
			}
		})
	} else {
		s.timer.Reset(retryWindow)
	}
}

func (s *retrySlot) take(endpoint string) bool {
	return s.takeForDial(endpoint, time.Time{})
}

// A parallel preconnect that started before the first timeout is not
// a retry. Preserve its full wait and leave the slot for the next dial.
func (s *retrySlot) takeForDial(endpoint string, dialStarted time.Time) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.endpoint != endpoint || time.Since(s.marked) >= retryWindow ||
		(!dialStarted.IsZero() && dialStarted.Before(s.marked)) {
		return false
	}
	s.endpoint = ""
	s.timer.Stop()
	return true
}

type startupWatch struct {
	mu     sync.Mutex
	active atomic.Bool
	// Fast path for reads when the stream is flowing without a deadline.
	observe           atomic.Bool
	closed            bool
	mode              pattern
	received          int
	timer             *time.Timer
	deadline          time.Time
	firstAttempt      bool
	regionalRequested bool
}

// Arm before the first write, so even a fast handshake cancels the timer.
func (c *recordConn) startWatch(mode pattern) {
	w := &c.watch
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed {
		return
	}
	w.mode = mode
	w.active.Store(true)
	w.observe.Store(true)
	w.deadline = time.Now().Add(helloWait)
	w.timer = time.AfterFunc(helloWait, c.expire)
}

// Keep each measured name independent, even when both share an IP.
// No dynamic per-host map or history beyond these short-lived slots.
type mediaRetries struct {
	primary, rr1GG6, rr1GV8S, burst retrySlot
}

func (r *mediaRetries) slot(mode pattern) *retrySlot {
	switch mode {
	case slowGG6Media:
		return &r.rr1GG6
	case slowGV8SMedia:
		return &r.rr1GV8S
	default:
		return &r.primary
	}
}

// Ignore small control writes and never extend a pending wait on another
// client write. Only incoming bytes can show that the peer responded.
func (c *recordConn) demand(n int) {
	w := &c.watch
	if n < requestBytes || !w.active.Load() {
		return
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if !w.active.Load() || !w.deadline.IsZero() || w.received == 0 {
		return
	}
	delay := remoteWait
	w.firstAttempt = false
	if w.received >= startupBytes {
		if n < reuseRequestBytes {
			return
		}
		delay = remoteReuseWait
		if w.mode == primaryMedia {
			delay = reuseWait
		}
	} else if w.mode.regional() && n >= reuseRequestBytes {
		// A regional server may finish TLS quickly but take several seconds
		// to produce the first media response, just as on a reused connection.
		delay = remoteReuseWait
		if (w.mode == slowGG6Media || w.mode == slowGV8SMedia) && c.retries != nil && !w.regionalRequested {
			w.regionalRequested = true
			// Keep the full first wait. A repeated silent startup on this
			// exact cache must not cost another 4.2s right after a timeout.
			if c.retries.slot(w.mode).takeForDial(c.RemoteAddr().String(), c.dialStarted) {
				delay = remoteWait
			} else {
				w.firstAttempt = true
			}
		}
	} else if w.mode == primaryMedia {
		if c.retries != nil && c.retries.primary.take(c.RemoteAddr().String()) {
			delay = retryWait
		} else {
			w.firstAttempt = true
			delay = firstWait
		}
	}
	w.deadline = time.Now().Add(delay)
	w.observe.Store(true)
	w.timer.Reset(delay)
}

func (w *startupWatch) stopLocked() {
	w.closed = true
	w.active.Store(false)
	w.observe.Store(false)
	if w.timer != nil {
		w.timer.Stop()
	}
}

func (c *recordConn) stopWatch() {
	c.watch.mu.Lock()
	c.watch.stopLocked()
	c.watch.mu.Unlock()
}

func (c *recordConn) expire() {
	w := &c.watch
	w.mu.Lock()
	// A previous callback can race a response or the next request.
	expired := w.active.Load() && !w.deadline.IsZero() && !time.Now().Before(w.deadline)
	if expired {
		if w.firstAttempt && c.retries != nil {
			c.retries.slot(w.mode).mark(c.RemoteAddr().String())
		}
		w.stopLocked()
	}
	w.mu.Unlock()
	if expired {
		_ = c.Conn.Close()
	}
}

func (c *recordConn) Read(p []byte) (int, error) {
	// Keep framing in wire order even if two goroutines call Read.
	c.readMu.Lock()
	defer c.readMu.Unlock()
	w := &c.watch
	var key string
	var began time.Time
	waiting := len(p) > 0 && c.stream.partial() && c.waitForRecord()
	if len(p) > 0 && !waiting {
		if key = c.burstKey(); key != "" {
			began = time.Now()
			if c.retries.burst.takeForDial(key, c.dialStarted) {
				waiting = c.waitForRecord()
			}
		}
	}
	n, err := c.Conn.Read(p)
	if err != nil {
		if n == 0 && !waiting {
			c.observeAbort(key, began)
		}
		c.stopWatch()
		return n, err
	}
	if waiting || (n > 0 && w.observe.Load()) {
		w.mu.Lock()
		if w.received < startupBytes {
			w.received += n
		}
		if !w.deadline.IsZero() {
			w.deadline = time.Time{}
			w.timer.Stop()
		}
		if w.received >= startupBytes {
			w.observe.Store(false)
		}
		w.mu.Unlock()
	}
	// Clear pending waits before parsing. startWatch publishes an immutable
	// mode via active before writing the first handshake bytes. Only the
	// primary caches have a measured short recovery window.
	if n > 0 && w.active.Load() && w.mode == primaryMedia {
		c.stream.feed(p[:n])
	}
	return n, err
}

func (c *recordConn) Close() error {
	c.stopWatch()
	return c.Conn.Close()
}
