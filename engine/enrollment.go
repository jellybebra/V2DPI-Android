// Adapted from V2DPI dns/warp.go. See licenses/V2DPI-MIT.txt.
package main

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"strings"
	"syscall"
	"time"
)

type warpRegistration struct {
	ID     string
	Token  string
	Config struct {
		Peers []struct {
			PublicKey string `json:"public_key"`
			Endpoint  struct{ V4 string }
		}
		Interface struct{ Addresses struct{ V4, V6 string } }
	}
}

func warpRequest(client *http.Client, method, path, token string, data map[string]string) (warpRegistration, error) {
	var result warpRegistration
	body, err := json.Marshal(data)
	if err != nil {
		return result, err
	}
	req, err := http.NewRequest(method, "https://api.cloudflareclient.com/v0a4471/reg"+path, bytes.NewReader(body))
	if err != nil {
		return result, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("CF-Client-Version", "a-6.35-4471")
	req.Header.Set("User-Agent", "V2DPI")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := client.Do(req)
	if err != nil {
		return result, err
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return result, registrationFailure(resp.StatusCode)
	}
	err = json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&result)
	return result, err
}

type warpEnrollment struct {
	ID, Token, PrivateKey, PublicKey string
}

func beginWarp(client *http.Client) (warpEnrollment, error) {
	var p warpEnrollment
	boot, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return p, err
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return p, err
	}
	priv, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return p, err
	}
	pub, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		return p, err
	}
	serial := make([]byte, 8)
	if _, err = rand.Read(serial); err != nil {
		return p, err
	}
	b64 := base64.StdEncoding.EncodeToString
	registered, err := warpRequest(client, "POST", "", "", map[string]string{
		"key": b64(boot.PublicKey().Bytes()), "tos": time.Now().UTC().Format(time.RFC3339Nano),
		"key_type": "curve25519", "tunnel_type": "wireguard", "model": "V2DPI",
		"serial": hex.EncodeToString(serial), "locale": "en_US", "install_id": "", "fcm_token": "",
	})
	if err != nil {
		return p, err
	}
	if registered.ID == "" || strings.ContainsAny(registered.ID, "/?#") || registered.Token == "" {
		return p, errors.New("Cloudflare WARP: incomplete registration")
	}
	return warpEnrollment{registered.ID, registered.Token, b64(priv), b64(pub)}, nil
}

func finishWarp(client *http.Client, pending warpEnrollment) (warpDevice, error) {
	var dev warpDevice
	if pending.ID == "" || pending.ID == ".." || pending.ID == "." || strings.ContainsAny(pending.ID, "/?#") || pending.Token == "" || pending.PrivateKey == "" || pending.PublicKey == "" {
		return dev, os.ErrInvalid
	}
	enrolled, err := warpRequest(client, "PATCH", "/"+url.PathEscape(pending.ID), pending.Token, map[string]string{"key": pending.PublicKey, "key_type": "secp256r1", "tunnel_type": "masque"})
	if err != nil {
		return dev, err
	}
	if len(enrolled.Config.Peers) == 0 {
		return dev, errors.New("Cloudflare WARP: missing peer")
	}
	peer := enrolled.Config.Peers[0]
	host, _, err := net.SplitHostPort(peer.Endpoint.V4)
	if err != nil {
		return dev, err
	}
	addrs := enrolled.Config.Interface.Addresses
	peerKey := peer.PublicKey
	if block, _ := pem.Decode([]byte(peerKey)); block != nil {
		peerKey = base64.StdEncoding.EncodeToString(block.Bytes)
	}
	dev = warpDevice{pending.PrivateKey, peerKey, host, []string{addrs.V4 + "/32", addrs.V6 + "/128"}}

	_, err = dev.settings()
	return dev, err
}

func publicIPv4(ip netip.Addr) bool {
	if !ip.Is4() || !ip.IsGlobalUnicast() || ip.IsPrivate() || ip.IsLoopback() || ip.IsLinkLocalUnicast() {
		return false
	}
	a := ip.As4()
	return a[0] != 0 && a[0] < 224 && !(a[0] == 100 && a[1]&192 == 64) && !(a[0] == 198 && (a[1] == 18 || a[1] == 19))
}

func warpClient(addresses []string, p *platform) *http.Client {
	t := &http.Transport{
		DisableKeepAlives: true, MaxResponseHeaderBytes: 32768,
		TLSHandshakeTimeout: 6 * time.Second,
		DialContext: func(ctx context.Context, network, remote string) (net.Conn, error) {
			if remote != "api.cloudflareclient.com:443" {
				return nil, os.ErrInvalid
			}
			d := net.Dialer{Timeout: 3500 * time.Millisecond, Control: func(_, _ string, c syscall.RawConn) error {
				var err error
				if e := c.Control(func(fd uintptr) { err = p.AutoDetectInterfaceControl(int(fd)) }); e != nil {
					return e
				}
				return err
			}}
			for _, address := range addresses {
				ip, err := netip.ParseAddr(address)
				if err != nil || !publicIPv4(ip) {
					continue
				}
				conn, err := d.DialContext(ctx, "tcp4", net.JoinHostPort(ip.String(), "443"))
				if err == nil {
					return &recordConn{Conn: conn, retries: &mediaRetries{}}, nil
				}
			}
			return nil, os.ErrNotExist
		},
	}
	return &http.Client{Transport: t, Timeout: 13 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
}

type registrationFailure int

func (e registrationFailure) Error() string { return "WARP enrollment unavailable" }

// Each call performs one step only. Kotlin must persist the pending record
// before attempting the idempotent device update. Never print HTTP errors.
func enrollmentCLI(p *platform, raw []byte, w io.Writer) error {
	var q struct {
		Addresses []string        `json:"addresses"`
		Pending   *warpEnrollment `json:"pending"`
	}
	if err := json.Unmarshal(raw, &q); err != nil || len(q.Addresses) == 0 || len(q.Addresses) > 8 {
		return os.ErrInvalid
	}
	client := warpClient(q.Addresses, p)
	defer client.CloseIdleConnections()
	var status string
	var result any
	var err error
	if q.Pending == nil {
		status = "PENDING"
		result, err = beginWarp(client)
	} else {
		status = "DEVICE"
		result, err = finishWarp(client, *q.Pending)
	}
	if err != nil {
		var code registrationFailure
		if errors.As(err, &code) {
			fmt.Fprintf(w, "HTTP %d\n", int(code))
		} else {
			fmt.Fprintln(w, "FAILED")
		}
		return nil
	}
	b, err := json.Marshal(result)
	if err != nil {
		return err
	}
	_, err = fmt.Fprintf(w, "%s %s\n", status, b)
	return err
}
