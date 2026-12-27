package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

const startupPriorityWindow = 1200 * time.Millisecond

// Match V2DPI dns/priority.go. A missed probe is tolerated only for the
// current route. A better candidate has to remain healthy for a full minute.
type memberHealth struct {
	eligible            bool
	successes, failures int
	since               time.Time
}

func (h *memberHealth) observe(now time.Time, healthy bool) {
	if healthy {
		h.failures = 0
		if h.successes == 0 {
			h.since = now
		}
		h.successes = min(2, h.successes+1)
		if h.successes == 2 {
			h.eligible = true
		}
	} else {
		h.successes = 0
		h.since = time.Time{}
		h.failures = min(2, h.failures+1)
		if h.failures == 2 {
			h.eligible = false
		}
	}
}

type priorityPolicy struct {
	active  int // 1-based, zero means VLESS is unavailable
	members []memberHealth
}

func (p *priorityPolicy) choose(now time.Time, results []probeResult) int {
	for i, r := range results {
		p.members[i].observe(now, r.healthy())
	}
	if p.active != 0 && !p.members[p.active-1].eligible {
		p.active = 0
	}
	for i, h := range p.members {
		if i+1 == p.active {
			break
		}
		if h.eligible && results[i].healthy() && (p.active == 0 || now.Sub(h.since) >= time.Minute) {
			p.active = i + 1
			break
		}
	}
	return p.active
}

type priorityOptions struct {
	Tags []string `json:"outbounds"`
}
type priorityRoute struct {
	outbound.Adapter
	manager adapter.OutboundManager
	tags    []string
	nodes   []adapter.Outbound
	active  atomic.Int32
	ready   chan struct{}
	waiters chan struct{}
	reset   chan struct{}
}

func (s *serverSignal) newPriority(ctx context.Context, _ adapter.Router, _ log.ContextLogger, tag string, o priorityOptions) (adapter.Outbound, error) {
	if s.pool != nil || tag != "vless" || len(o.Tags) < 2 || len(o.Tags) > maxMembers {
		return nil, os.ErrInvalid
	}
	for i, t := range o.Tags {
		if t != fmt.Sprintf("member-%d", i) {
			return nil, os.ErrInvalid
		}
	}
	p := &priorityRoute{
		Adapter: outbound.NewAdapter("priority", tag, []string{"tcp", "udp"}, o.Tags),
		manager: service.FromContext[adapter.OutboundManager](ctx), tags: o.Tags,
		ready: make(chan struct{}), waiters: make(chan struct{}, 128), reset: make(chan struct{}, 1),
	}
	s.pool = p
	return p, nil
}
func (p *priorityRoute) Start(stage adapter.StartStage, _ *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	for _, tag := range p.tags {
		node, ok := p.manager.Outbound(tag)
		if !ok || node.Type() != "vless" {
			return os.ErrInvalid
		}
		p.nodes = append(p.nodes, node)
	}
	return nil
}

var errNoServer = errors.New("no available VLESS server")

func (p *priorityRoute) selected(ctx context.Context) (adapter.Outbound, error) {
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	if p.active.Load() == 0 {
		select {
		case <-p.ready:
		case p.waiters <- struct{}{}:
			defer func() { <-p.waiters }()
			select {
			case <-p.ready:
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		default:
			return nil, errNoServer
		}
	}
	n := int(p.active.Load())
	if n <= 0 || n > len(p.nodes) {
		return nil, errNoServer
	}
	return p.nodes[n-1], nil
}
func (p *priorityRoute) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	d, err := p.selected(ctx)
	if err != nil {
		return nil, err
	}
	return d.DialContext(ctx, network, to)
}
func (p *priorityRoute) ListenPacket(ctx context.Context, to M.Socksaddr) (net.PacketConn, error) {
	d, err := p.selected(ctx)
	if err != nil {
		return nil, err
	}
	return d.ListenPacket(ctx, to)
}

func (p *priorityRoute) report(w io.Writer, active int, results []probeResult) {
	var line strings.Builder
	fmt.Fprintf(&line, "POOL %d", active)
	for _, r := range results {
		fmt.Fprintf(&line, " %s", r)
	}
	fmt.Fprintln(w, line.String())
}

func (p *priorityRoute) changed() {
	select {
	case p.reset <- struct{}{}:
	default:
	}
}

func (p *priorityRoute) monitor(ctx context.Context, w io.Writer, check func(context.Context, probeDialer) probeResult, interval, window time.Duration) {
	done := sync.OnceFunc(func() { close(p.ready) })
	defer done()
	n := len(p.nodes)
	policy := priorityPolicy{members: make([]memberHealth, n)}
	connected := false
	ticks := time.NewTicker(interval)
	defer ticks.Stop()
	for {
		cycle, cancel := context.WithCancel(ctx)
		reports := parallelChecks(cycle, p.nodes, check)
		results := make([]probeResult, n)
		var grace <-chan time.Time
		if !connected {
			grace = time.After(window)
		}
		best, pending := n, 0
		restart := false
		for left := n; left > 0 && !restart; {
			select {
			case <-ctx.Done():
				cancel()
				return
			case <-p.reset:
				restart = true
				continue
			case <-grace:
				grace = nil
				pending = n
			case r := <-reports:
				left--
				results[r.i] = r.result
				if connected {
					continue
				}
				if r.result.healthy() {
					best = min(best, r.i)
				}
				for pending < n && results[pending].status != "" {
					pending++
				}
			}
			if best < pending {
				connected = true
				grace = nil
				policy.active = best + 1
				policy.members[best].eligible = true
				p.active.Store(int32(policy.active))
				done()
				if left > 0 {
					p.report(w, policy.active, results)
				}
			}
		}
		cancel()
		if !restart {
			p.active.Store(int32(policy.choose(time.Now(), results)))
			done()
			p.report(w, policy.active, results)
			select {
			case <-ctx.Done():
				return
			case <-ticks.C:
				continue
			case <-p.reset:
			}
		}
		// Never reuse successes obtained on a different physical network.
		ticks.Reset(interval)
		p.active.Store(0)
		policy = priorityPolicy{members: make([]memberHealth, n)}
		connected = false
		p.report(w, -1, make([]probeResult, n))
	}
}
