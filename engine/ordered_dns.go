package main

import (
	"context"
	"strings"

	mdns "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

// Within one live, authenticated DoH reply, try the edge that transferred the
// complete Discord page first. Keep every alternate, TTL and signature. Never
// add an address, filter records or keep a second cache.
type orderedDNS struct{ adapter.DNSTransport }

func newOrderedDNS(ctx context.Context, l log.ContextLogger, tag string, o option.RemoteHTTPSDNSServerOptions) (adapter.DNSTransport, error) {
	d, err := transport.NewHTTPS(ctx, l, tag, o)
	if err != nil {
		return nil, err
	}
	return &orderedDNS{d}, nil
}

func preferDiscordEdge(msg *mdns.Msg) {
	if msg == nil || msg.Truncated || msg.Rcode != mdns.RcodeSuccess || len(msg.Question) != 1 {
		return
	}
	q := msg.Question[0]
	if q.Qtype != mdns.TypeA || q.Qclass != mdns.ClassINET || !msg.Response {
		return
	}
	var preferred string
	switch strings.ToLower(q.Name) {
	case "discord.com.":
		preferred = "162.159.136.232"
	case "cdn.prod.website-files.com.":
		preferred = "104.18.161.117"
	default:
		return
	}
	first := -1
	for i, rr := range msg.Answer {
		a, ok := rr.(*mdns.A)
		if !ok || a.Hdr.Class != q.Qclass || !strings.EqualFold(a.Hdr.Name, q.Name) {
			continue
		}
		if first < 0 {
			first = i
		}
		if a.A.String() == preferred {
			msg.Answer[first], msg.Answer[i] = msg.Answer[i], msg.Answer[first]
			return
		}
	}
}

func (d *orderedDNS) Exchange(ctx context.Context, req *mdns.Msg) (*mdns.Msg, error) {
	reply, err := d.DNSTransport.Exchange(ctx, req)
	if err == nil {
		preferDiscordEdge(reply)
	}
	return reply, err
}

func (d *orderedDNS) ExchangeAsync(ctx context.Context, req *mdns.Msg, callback func(*mdns.Msg, error)) {
	d.DNSTransport.ExchangeAsync(ctx, req, func(reply *mdns.Msg, err error) {
		if err == nil {
			preferDiscordEdge(reply)
		}
		callback(reply, err)
	})
}
