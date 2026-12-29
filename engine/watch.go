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

// A healthy first response can take more than a second on both local
// edges. Keep the existing shorter bound for one retry to a silent edge.
// Only one endpoint is held per outbound. It expires even if the player
// does not reconnect. No URL, activity log or per-video state.
type retrySlot struct {
	mu       sync.Mutex
	endpoint string
	until    time.Time
	timer    *time.Timer
}

func (s *retrySlot) mark(endpoint string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.endpoint = endpoint
	s.until = time.Now().Add(retryWindow)
	if s.timer == nil {
		s.timer = time.AfterFunc(retryWindow, func() {
			s.mu.Lock()
			defer s.mu.Unlock()
			if !time.Now().Before(s.until) {
				s.endpoint = ""
			}
		})
	} else {
		s.timer.Reset(retryWindow)
	}
}

func (s *retrySlot) take(endpoint string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.endpoint != endpoint || !time.Now().Before(s.until) {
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
	observe      atomic.Bool
	closed       bool
	mode         pattern
	received     int
	timer        *time.Timer
	deadline     time.Time
	firstAttempt bool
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
	} else if w.mode == regionalMedia && n >= reuseRequestBytes {
		// A regional server may finish TLS quickly but take several seconds
		// to produce the first media response, just as on a reused connection.
		delay = remoteReuseWait
	} else if w.mode == primaryMedia {
		if c.retries != nil && c.retries.take(c.RemoteAddr().String()) {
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
			c.retries.mark(c.RemoteAddr().String())
		}
		w.stopLocked()
	}
	w.mu.Unlock()
	if expired {
		_ = c.Conn.Close()
	}
}

func (c *recordConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	w := &c.watch
	if err != nil {
		c.stopWatch()
	} else if n > 0 && w.observe.Load() {
		w.mu.Lock()
		w.received += n
		if !w.deadline.IsZero() {
			w.deadline = time.Time{}
			w.timer.Stop()
		}
		if w.received >= startupBytes {
			w.observe.Store(false)
		}
		w.mu.Unlock()
	}
	return n, err
}

func (c *recordConn) Close() error {
	c.stopWatch()
	return c.Conn.Close()
}
