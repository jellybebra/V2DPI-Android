package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"strings"
	"time"
)

const maxSubscriptionBytes = 4 << 20

var (
	errSubscriptionSize     = errors.New("subscription exceeds limit")
	errSubscriptionRedirect = errors.New("unsafe subscription redirect")
)

type sourceStatus int

func (sourceStatus) Error() string { return "subscription request failed" }

func validSource(u *url.URL) bool {
	return u != nil && (u.Scheme == "http" || u.Scheme == "https") && u.User == nil && u.Hostname() != "" && len(u.String()) <= 16384
}

// This client is separate from application traffic. It only retrieves a URL
// explicitly added by the user. HTTP support does not relax Android's default
// cleartext policy. Never mirror the URL, headers or a provider error to logs.
func downloadSubscription(ctx context.Context, source string, t *http.Transport) ([]byte, error) {
	req, err := http.NewRequestWithContext(ctx, "GET", source, nil)
	if err != nil || !validSource(req.URL) {
		return nil, os.ErrInvalid
	}
	req.Header.Set("User-Agent", "V2DPI/1.0")
	client := http.Client{Transport: t, Timeout: 25 * time.Second, CheckRedirect: func(next *http.Request, via []*http.Request) error {
		if len(via) > 5 || !validSource(next.URL) || (via[len(via)-1].URL.Scheme == "https" && next.URL.Scheme != "https") {
			return errSubscriptionRedirect
		}
		next.Header.Del("Referer")
		return nil
	}}
	defer client.CloseIdleConnections()
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, sourceStatus(resp.StatusCode)
	}
	if resp.ContentLength > maxSubscriptionBytes {
		return nil, errSubscriptionSize
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxSubscriptionBytes+1))
	if len(body) > maxSubscriptionBytes {
		return nil, errSubscriptionSize
	}
	return body, err
}

// CGO is disabled. Resolve each hop with Android's current network resolver
// over the same private stdin/stdout pipes as the initial configuration.
func subscriptionCLI(scanner *bufio.Scanner, w io.Writer) error {
	return sourceCLI(scanner, w, false)
}

func sourceCLI(scanner *bufio.Scanner, w io.Writer, publicOnly bool) error {
	source := scanner.Text()
	if publicOnly && !strings.HasPrefix(source, "https://") {
		return os.ErrInvalid
	}
	transport := &http.Transport{
		MaxResponseHeaderBytes: 64 << 10,
		DisableKeepAlives:      true,
		DialContext: func(ctx context.Context, _ string, address string) (net.Conn, error) {
			host, port, err := net.SplitHostPort(address)
			if err != nil || strings.ContainsAny(host, "\r\n\t ") {
				return nil, os.ErrInvalid
			}
			ips := []string{host}
			if net.ParseIP(host) == nil {
				fmt.Fprintln(w, "RESOLVE", host)
				if !scanner.Scan() {
					return nil, os.ErrInvalid
				}
				ips = strings.Fields(scanner.Text())
			}
			ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
			defer cancel()
			for _, ip := range ips {
				if publicOnly {
					a, e := netip.ParseAddr(ip)
					if e != nil || !publicIPv4(a) {
						continue
					}
				}
				if net.ParseIP(ip) == nil {
					continue
				}
				c, err := new(net.Dialer).DialContext(ctx, "tcp", net.JoinHostPort(ip, port))
				if err == nil {
					return c, nil
				}
			}
			return nil, os.ErrNotExist
		},
	}
	body, err := downloadSubscription(context.Background(), source, transport)
	var status sourceStatus
	switch {
	case publicOnly && errors.As(err, &status):
		fmt.Fprintf(w, "HTTP %d\n", status)
	case errors.Is(err, errSubscriptionSize):
		fmt.Fprintln(w, "SIZE")
	case errors.Is(err, errSubscriptionRedirect):
		fmt.Fprintln(w, "REDIRECT")
	case err != nil:
		fmt.Fprintln(w, "FAILED")
	default:
		fmt.Fprintln(w, "DATA", len(body))
		_, err = w.Write(body)
		return err
	}
	return nil
}
