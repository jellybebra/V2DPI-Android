package main

import (
	"context"
	"errors"
	"net"
	"reflect"
	"testing"

	mdns "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
)

type testResolver struct {
	adapter.DNSTransport
	msg *mdns.Msg
	err error
}

func (r testResolver) Exchange(context.Context, *mdns.Msg) (*mdns.Msg, error) {
	return r.msg.Copy(), r.err
}
func (r testResolver) ExchangeAsync(ctx context.Context, req *mdns.Msg, callback func(*mdns.Msg, error)) {
	callback(r.Exchange(ctx, req))
}

func TestDiscordPrefersOnlyLiveAnswer(t *testing.T) {
	msg := new(mdns.Msg)
	msg.SetQuestion("Discord.COM.", mdns.TypeA)
	msg.Response = true
	for _, addr := range []string{"192.0.2.1", "192.0.2.2", "162.159.136.232"} {
		msg.Answer = append(msg.Answer, &mdns.A{Hdr: mdns.RR_Header{Name: "discord.com.", Rrtype: mdns.TypeA, Class: mdns.ClassINET, Ttl: 170}, A: net.ParseIP(addr)})
	}
	d := &orderedDNS{testResolver{msg: msg}}
	check := func(reply *mdns.Msg, err error) {
		t.Helper()
		if err != nil || len(reply.Answer) != 3 {
			t.Fatalf("reply error: %v", err)
		}
		want := msg.Copy()
		want.Answer[0], want.Answer[2] = want.Answer[2], want.Answer[0]
		if !reflect.DeepEqual(reply, want) {
			t.Fatalf("DNS record lost or changed: %v", reply)
		}
	}
	check(d.Exchange(t.Context(), nil))
	d.ExchangeAsync(t.Context(), nil, check)
	d.DNSTransport = testResolver{msg: msg, err: errors.New("failure")}
	if reply, err := d.Exchange(t.Context(), nil); err == nil || !reflect.DeepEqual(reply, msg.Copy()) {
		t.Fatal("altered error response")
	}
	for _, change := range []func(*mdns.Msg){
		func(m *mdns.Msg) { m.Question[0].Name = "other.example." },
		func(m *mdns.Msg) { m.Question[0].Qtype = mdns.TypeAAAA },
		func(m *mdns.Msg) { m.Answer = m.Answer[:2] },
		func(m *mdns.Msg) { m.Answer[2].Header().Name = "another.example." },
		func(m *mdns.Msg) { m.Truncated = true },
		func(m *mdns.Msg) { m.Rcode = mdns.RcodeNameError },
	} {
		r := msg.Copy()
		change(r)
		before := r.Copy()
		preferDiscordEdge(r)
		if !reflect.DeepEqual(r, before) {
			t.Fatal("unexpected DNS override")
		}
	}
}
