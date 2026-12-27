// Executed from the APK's read-only native library directory, under the app UID.
// Configuration travels through an anonymous pipe, never in args or shared storage.
package main

import (
	"bufio"
	"context"
	"fmt"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/certificate"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/adapter/inbound"
	"github.com/sagernet/sing-box/adapter/outbound"
	services "github.com/sagernet/sing-box/adapter/service"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/direct"
	"github.com/sagernet/sing-box/protocol/tun"
	"github.com/sagernet/sing/common/json"
	"github.com/sagernet/sing/service"
	"golang.org/x/sys/unix"
	"net"
	"os"
	"strings"
	"time"
)

func build(raw []byte, p *platform, signals *serverSignal) (*box.Box, error) {
	in := inbound.NewRegistry()
	tun.RegisterInbound(in)
	out := outbound.NewRegistry()
	direct.RegisterOutbound(out)
	outbound.Register[option.DirectOutboundOptions](out, "mobile", newMobile)
	outbound.Register[option.DirectOutboundOptions](out, "telegram-ws", newTelegram)
	outbound.Register[serverOptions](out, "vless", signals.create)
	outbound.Register[priorityOptions](out, "priority", signals.newPriority)
	dnsRegistry := dns.NewTransportRegistry()
	transport.RegisterUDP(dnsRegistry)
	transport.RegisterHTTPS(dnsRegistry)
	dns.RegisterTransport[option.RemoteHTTPSDNSServerOptions](dnsRegistry, "ordered-https", newOrderedDNS)
	ctx := box.Context(context.Background(), in, out, endpoint.NewRegistry(), dnsRegistry, services.NewRegistry(), certificate.NewRegistry())
	ctx = service.ContextWith[adapter.PlatformInterface](ctx, p)
	options, err := json.UnmarshalExtendedContext[option.Options](ctx, raw)
	if err != nil {
		return nil, err
	}
	return box.New(box.Options{Context: ctx, Options: options})
}
func handshake(p *platform, socket string, probe bool) error {
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: socket, Net: "unix"})
	if err != nil {
		return err
	}
	defer ln.Close()
	ln.SetDeadline(time.Now().Add(8 * time.Second))
	fmt.Println("LISTEN")
	conn, err := ln.AcceptUnix()
	if err != nil {
		return err
	}
	p.bridge = conn
	conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	var data [1]byte
	ctl := make([]byte, unix.CmsgSpace(4))
	n, lenCtl, flags, _, err := conn.ReadMsgUnix(data[:], ctl)
	if err != nil {
		return err
	}
	if probe && n == 1 && data[0] == 'B' && lenCtl == 0 && flags&unix.MSG_CTRUNC == 0 {
		return conn.SetDeadline(time.Time{})
	}
	if probe || n != 1 || data[0] != 'T' || flags&unix.MSG_CTRUNC != 0 {
		return os.ErrInvalid
	}
	m, err := unix.ParseSocketControlMessage(ctl[:lenCtl])
	if err != nil || len(m) != 1 {
		return os.ErrInvalid
	}
	fds, err := unix.ParseUnixRights(&m[0])
	if err != nil || len(fds) != 1 || fds[0] < 3 {
		return os.ErrInvalid
	}
	p.fd = fds[0]
	unix.CloseOnExec(p.fd)
	return conn.SetDeadline(time.Time{})
}
func run() error {
	if len(os.Args) != 2 {
		return os.ErrInvalid
	}
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 8192), 256*1024)
	if !scanner.Scan() {
		return os.ErrInvalid
	}
	if os.Args[1] == "subscription" {
		return subscriptionCLI(scanner, os.Stdout)
	}
	p := &platform{}
	signals := &serverSignal{}
	instance, err := build(scanner.Bytes(), p, signals)
	if err != nil {
		return fmt.Errorf("config: %w", err)
	}
	defer instance.Close()
	if os.Args[1] == "check" {
		fmt.Println("OK")
		return nil
	}
	probe := strings.HasPrefix(os.Args[1], "probe:")
	if err = handshake(p, strings.TrimPrefix(os.Args[1], "probe:"), probe); err != nil {
		return fmt.Errorf("bridge: %w", err)
	}
	defer p.bridge.Close()
	var totals meter
	instance.Router().AppendTracker(&totals)
	if err = instance.Start(); err != nil {
		return fmt.Errorf("start: %w", err)
	}
	if probe {
		return runProbes(instance.Outbound(), os.Stdout)
	}
	fmt.Println("READY")
	signals.start(os.Stdout)
	if pool := signals.pool; pool != nil {
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		go pool.monitor(ctx, os.Stdout, publicTargets.check, 10*time.Second, startupPriorityWindow)
	}

	for scanner.Scan() {
		switch scanner.Text() {
		case "stop":
			return nil
		case "stats":
			fmt.Println(totals.line())
		case "network":
			instance.Router().ResetNetwork()
			if signals.pool != nil {
				signals.pool.changed()
			}
		}
	}
	return scanner.Err()
}
func main() {
	if err := run(); err != nil {
		if len(os.Args) == 2 && os.Args[1] == "check" {
			fmt.Fprintln(os.Stderr, err)
		}
		fmt.Println("ERROR")
		os.Exit(1)
	}
}
