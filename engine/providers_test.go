package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"testing"

	"github.com/xtls/xray-core/app/proxyman"
	"github.com/xtls/xray-core/transport/internet/masque"
	xt "github.com/xtls/xray-core/transport/internet/tls"
)

type fakeEnrollment func(*http.Request) (*http.Response, error)

func (f fakeEnrollment) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestEnrollmentResumesSameDeviceAndUsesMasque(t *testing.T) {
	posts, patches := 0, 0
	client := &http.Client{Transport: fakeEnrollment(func(r *http.Request) (*http.Response, error) {
		defer r.Body.Close()
		if r.URL.Host != "api.cloudflareclient.com" || r.URL.Scheme != "https" {
			t.Fatal("wrong API origin")
		}
		var fields map[string]string
		if err := json.NewDecoder(r.Body).Decode(&fields); err != nil {
			t.Fatal(err)
		}
		code, body := 200, ""
		switch r.Method {
		case "POST":
			posts++
			if fields["tos"] == "" || fields["key_type"] != "curve25519" || r.Header.Get("Authorization") != "" {
				t.Fatal("wrong bootstrap")
			}
			body = `{"id":"test-device","token":"test-token"}`
		case "PATCH":
			patches++
			if !strings.HasSuffix(r.URL.Path, "/test-device") || fields["tunnel_type"] != "masque" ||
				fields["key_type"] != "secp256r1" || r.Header.Get("Authorization") != "Bearer test-token" {
				t.Fatal("wrong update")
			}
			if patches == 1 {
				code, body = 503, "private-error-body"
			} else {
				body = fmt.Sprintf(`{"config":{"peers":[{"public_key":%q,"endpoint":{"v4":"192.0.2.3:443"}}],"interface":{"addresses":{"v4":"172.16.0.2","v6":"fd00::7"}}}}`, fields["key"])
			}
		default:
			t.Fatal("unexpected method")
		}
		return &http.Response{StatusCode: code, Body: io.NopCloser(strings.NewReader(body))}, nil
	})}
	pending, err := beginWarp(client)
	if err != nil {
		t.Fatal(err)
	}
	_, err = finishWarp(client, pending)
	if !errors.Is(err, registrationFailure(503)) || strings.Contains(err.Error(), "private") {
		t.Fatal("bad failure handling")
	}
	raw, err := json.Marshal(pending)
	if err != nil {
		t.Fatal(err)
	}
	var resumed warpEnrollment
	if err = json.Unmarshal(raw, &resumed); err != nil {
		t.Fatal(err)
	}
	device, err := finishWarp(client, resumed)
	if err != nil || posts != 1 || patches != 2 {
		t.Fatal("registration repeated or update failed", err)
	}
	cfg, err := warpCore(warpOptions{Device: device}, 7)
	if err != nil {
		t.Fatal(err)
	}
	if len(cfg.Inbound) != 0 || len(cfg.Outbound) != 1 {
		t.Fatal("unexpected listener")
	}
	stream := decodeConfig[*proxyman.SenderConfig](t, cfg.Outbound[0].SenderSettings).StreamSettings
	tls := decodeConfig[*xt.Config](t, stream.SecuritySettings[0])
	m := decodeConfig[*masque.Config](t, stream.TransportSettings[0].Settings)
	if stream.ProtocolName != "masque" || len(tls.NextProtocol) != 1 || tls.NextProtocol[0] != "h3" ||
		tls.ServerName != "consumer-masque-proxy.cloudflareclient.com" || m.Warp == nil || len(m.Warp.PublicKey) == 0 ||
		m.Host != masque.WarpHost || m.Path != masque.WarpPath {
		t.Fatal("lost MASQUE settings")
	}
	for _, bad := range []string{"127.0.0.1", "169.254.169.254", "10.0.0.5", "100.64.0.8", "198.18.1.1", "::1"} {
		device.Endpoint = bad
		if _, err = device.settings(); err == nil {
			t.Fatal("accepted private endpoint")
		}
	}
}

func TestEnrollmentRejectsInvalidOrPrivateRequests(t *testing.T) {
	for _, id := range []string{"", ".", "..", "p/q", "id?a", "a#b"} {
		_, err := finishWarp(nil, warpEnrollment{ID: id, Token: "token", PrivateKey: "one", PublicKey: "two"})
		if err == nil {
			t.Fatal("malformed device id accepted")
		}
	}
	for _, s := range []string{"0.1.1.1", "100.127.255.255", "224.2.2.2", "10.0.0.1", "127.0.0.1", "198.19.0.1", "192.168.1.1", "169.254.1.1", "::ffff:127.0.0.1"} {
		if publicIPv4(netip.MustParseAddr(s)) {
			t.Fatal("non-public address")
		}
	}
}

func TestExitReportIsStrictAndRedacted(t *testing.T) {
	for _, mode := range []string{"on", "plus", "off"} {
		loc, active := readTrace("ip=203.0.113.42\nloc=FR\nwarp=" + mode + "\n")
		if loc != "FR" || active != (mode != "off") {
			t.Fatal("wrong exit report")
		}
		var b bytes.Buffer
		exitReport{country: loc, warp: active, udp: true, ms: 140}.write(&b, 3)
		if strings.Contains(b.String(), "203.0.113.") || !strings.HasPrefix(b.String(), "EXIT 3 140 FR ") {
			t.Fatal("bad report")
		}
	}
	for _, s := range []string{"ip=bad\nloc=JP\nwarp=off", "ip=192.0.2.1\nloc=us\nwarp=on",
		"ip=192.0.2.1\nloc=FR", "ip=127.0.0.1\nloc=FR\nwarp=off", "ip=192.0.2.1\nloc=FR\nwarp=unknown"} {
		if c, w := readTrace(s); c != "" || w {
			t.Fatal("accepted invalid trace")
		}
	}
}

type testPacketSink struct {
	net.PacketConn
	count  int
	failed bool
}

func (s *testPacketSink) WriteTo(p []byte, to net.Addr) (int, error) {
	if len(p) == 0 || !bytes.Equal(p, quicInitial) || to.String() != "192.0.2.3:443" {
		s.failed = true
	}
	s.count++
	return len(p), nil
}

func TestWarpBootstrapCancellation(t *testing.T) {
	sink := new(testPacketSink)
	to := net.UDPAddrFromAddrPort(netip.MustParseAddrPort("192.0.2.3:443"))
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if !errors.Is(prepareWarp(ctx, sink, to), context.Canceled) || sink.count != 0 {
		t.Fatal("ignored cancellation")
	}
	if err := prepareWarp(context.Background(), sink, to); err != nil || sink.count != 6 || sink.failed {
		t.Fatal("wrong bootstrap")
	}
}

func TestSpeedTestOnlySendsSyntheticPayload(t *testing.T) {
	for _, up := range []bool{false, true} {
		payload := make([]byte, 262144)
		peer := fakeEnrollment(func(r *http.Request) (*http.Response, error) {
			if r.URL.Host != "speed.cloudflare.com" || r.URL.Scheme != "https" || r.Header.Get("Authorization") != "" || r.Header.Get("Cookie") != "" {
				t.Fatal("wrong speed target")
			}
			response := payload
			if up {
				if r.Method != "POST" || r.URL.Path != "/__up" || r.ContentLength != int64(len(payload)) {
					t.Fatal("unexpected upload")
				}
				b, err := io.ReadAll(r.Body)
				r.Body.Close()
				if err != nil || !bytes.Equal(b, payload) {
					t.Fatal("upload must use exactly 256 KiB of zeroes")
				}
				response = nil
			} else if r.Method != "GET" || r.URL.Path != "/__down" || r.URL.Query().Get("bytes") != "262144" {
				t.Fatal("unexpected download")
			}
			return &http.Response{StatusCode: 200, Body: io.NopCloser(bytes.NewReader(response))}, nil
		})
		if transferSpeed(context.Background(), peer, up) <= 0 {
			t.Fatal("no result")
		}
	}
	for _, code := range []int{200, 302, 403} {
		bad := fakeEnrollment(func(*http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: code, Body: io.NopCloser(strings.NewReader("wrong length"))}, nil
		})
		if transferSpeed(context.Background(), bad, false) != 0 {
			t.Fatal("invalid speed accepted")
		}
	}
}
