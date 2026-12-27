package main

import (
	"bytes"
	"context"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"io"
	"net"
	"net/http/httptest"
	"strconv"
	"sync/atomic"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	"github.com/xtls/xray-core/app/proxyman"
	xn "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/transport/internet"
	xgrpc "github.com/xtls/xray-core/transport/internet/grpc"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	"github.com/xtls/xray-core/transport/internet/stat"
	xt "github.com/xtls/xray-core/transport/internet/tls"
)

// Substitute only the last physical dial, just as Android substitutes a
// protected socket. The real Xray transport and certificate checks run.
type localEndpoint struct {
	address string
	count   atomic.Int32
}

func (d *localEndpoint) DialContext(ctx context.Context, network string, to M.Socksaddr) (net.Conn, error) {
	if network != "tcp" || to.Fqdn != "vpn.example.org" || to.Port != 8443 {
		return nil, errors.New("unexpected peer")
	}
	d.count.Add(1)
	return new(net.Dialer).DialContext(ctx, "tcp", d.address)
}
func (d *localEndpoint) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, errors.New("unexpected UDP")
}

func TestTransportOnlyUsesRegisteredEndpoint(t *testing.T) {
	opt := &internet.SocketConfig{Mark: transportID.Add(1)}
	dest := xn.TCPDestination(xn.DomainAddress("vpn.example.org"), 8443)
	var probe endpointProbe
	dial := func(to xn.Destination) { _, _ = (vpnDialer{}).Dial(context.Background(), nil, to, opt) }
	dial(dest)
	transportDialers.Store(opt.Mark, &serverDialer{net: &probe, addr: M.ParseSocksaddr("vpn.example.org:8443"), signal: new(serverSignal)})
	dial(xn.TCPDestination(dest.Address, 443))
	dial(xn.TCPDestination(xn.DomainAddress("other.example.org"), 8443))
	if probe.calls != 0 {
		t.Fatal("unexpected physical connection")
	}
	dial(dest)
	transportDialers.Delete(opt.Mark)
	dial(dest)
	if probe.calls != 1 {
		t.Fatal("missing or stale registration")
	}
}

func TestTransportRoundTrip(t *testing.T) {
	tlsTest := httptest.NewTLSServer(nil)
	cert := tlsTest.TLS.Certificates[0]
	tlsTest.Close()
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: cert.Certificate[0]})
	key, err := x509.MarshalPKCS8PrivateKey(cert.PrivateKey)
	if err != nil {
		t.Fatal(err)
	}
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: key})
	cases := []linkTransport{
		{Type: "grpc", Service: "transport", Mode: "gun"},
		{Type: "grpc", Service: "transport2", Mode: "multi", Authority: "example.com"},
		{Type: "xhttp", Host: "example.com", Path: "/client", Mode: "auto"},
		{Type: "xhttp", Host: "example.com", Path: "/stream", Mode: "stream-one"},
		{Type: "xhttp", Host: "example.com", Path: "/test", Mode: "packet-up"},
		{Type: "xhttp", Host: "example.com", Path: "/files", Mode: "stream-up"},
	}
	for _, tr := range cases {
		t.Run(tr.Type+"-"+tr.Mode, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
			defer cancel()
			o := testDesktopServer()
			o.TLS.Reality = nil
			o.TLS.UTLS = nil
			o.TLS.ServerName = "example.com"
			o.TLS.ALPN = []string{"h2"}
			o.SpiderX = ""
			o.Flow = ""
			o.Transport = tr
			id := transportID.Add(1)
			cfg, err := buildDesktopConfig(o, id)
			if err != nil {
				t.Fatal(err)
			}
			stream := decodeConfig[*proxyman.SenderConfig](t, cfg.Outbound[0].SenderSettings).StreamSettings
			client, err := internet.ToMemoryStreamConfig(stream)
			if err != nil {
				t.Fatal(err)
			}
			client.SecuritySettings.(*xt.Config).Certificate = []*xt.Certificate{{Certificate: certPEM, Usage: xt.Certificate_AUTHORITY_VERIFY}}
			serverCert := serial.ToTypedMessage(&xt.Config{NextProtocol: []string{"h2"}, Certificate: []*xt.Certificate{{Certificate: certPEM, Key: keyPEM, OneTimeLoading: true}}})
			stream.SecuritySettings = []*serial.TypedMessage{serverCert}
			stream.SocketSettings = nil
			server, err := internet.ToMemoryStreamConfig(stream)
			if err != nil {
				t.Fatal(err)
			}
			tmp, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			port := tmp.Addr().(*net.TCPAddr).Port
			tmp.Close()
			listen := xgrpc.Listen
			if tr.Type == "xhttp" {
				listen = splithttp.ListenXH
			}
			msg := []byte("Android V2DPI transport test")
			ready := make(chan error, 1)
			listener, err := listen(ctx, xn.ParseAddress("127.0.0.1"), xn.Port(port), server, func(c stat.Connection) {
				go func() {
					body := make([]byte, len(msg))
					_, e := io.ReadFull(c, body)
					if e == nil && !bytes.Equal(body, msg) {
						e = errors.New("unexpected request")
					}
					if e == nil {
						_, e = c.Write(body)
					}
					ready <- e
					<-ctx.Done()
					c.Close()
				}()
			})
			if err != nil {
				t.Fatal(err)
			}
			defer listener.Close()
			endpoint := &localEndpoint{address: net.JoinHostPort("127.0.0.1", strconv.Itoa(port))}
			// Xray's gRPC listener binds in a goroutine and returns before
			// listen(2). Wait for the loopback socket before starting the client.
			if tr.Type == "grpc" {
				deadline := time.Now().Add(2 * time.Second)
				for {
					raw, bindErr := net.DialTimeout("tcp4", endpoint.address, 100*time.Millisecond)
					if bindErr == nil {
						raw.Close()
						break
					}
					if time.Now().After(deadline) {
						t.Fatal("local gRPC listener did not start")
					}
					time.Sleep(5 * time.Millisecond)
				}
			}
			transport := &serverDialer{net: endpoint, addr: M.ParseSocksaddr("vpn.example.org:8443"), signal: new(serverSignal)}
			transportDialers.Store(id, transport)
			defer transportDialers.Delete(id)
			done := make(chan error, 1)
			go func() {
				dest := xn.TCPDestination(xn.DomainAddress("vpn.example.org"), 8443)
				conn, e := internet.Dial(context.WithValue(ctx, dialKey{}, transport), dest, client)
				if e != nil {
					done <- e
					return
				}
				defer conn.Close()
				if _, e = conn.Write(msg); e == nil {
					body := make([]byte, len(msg))
					_, e = io.ReadFull(conn, body)
					if e == nil && !bytes.Equal(body, msg) {
						e = errors.New("unexpected response")
					}
				}
				done <- e
			}()
			for _, ch := range []chan error{done, ready} {
				select {
				case e := <-ch:
					if e != nil {
						t.Fatal(e)
					}
				case <-ctx.Done():
					t.Fatalf("timeout, protected dials %d", endpoint.count.Load())
				}
			}
			if endpoint.count.Load() == 0 {
				t.Fatal("protected dialer was not used")
			}
		})
	}
}
