package main

import (
	"bytes"
	"encoding/binary"
	"net"
	"slices"
	"testing"
)

type siteCapture struct {
	net.Conn
	wire bytes.Buffer
	ends []int
}

func (c *siteCapture) Write(p []byte) (int, error) {
	n, err := c.wire.Write(p)
	c.ends = append(c.ends, c.wire.Len())
	return n, err
}

func TestSitePacingAndContent(t *testing.T) {
	for _, tc := range []struct {
		host    string
		compact bool
		mode    pattern
		cuts    []int
	}{
		{"www.instagram.com", false, site, []int{1, 2, 6, 1240}},
		{"www.facebook.com", false, site, []int{1, 2, 6, 1240}},
		{"m.facebook.com", false, site, []int{1, 2, 6, 1240}},
		{"www.linkedin.com", false, site, []int{1, 2, 6, 1240}},
		{"x.com", false, xSite, []int{1240}},
		{"vercel.com", false, pacedSite, []int{1240}},
		{"vercel.com", true, regular, nil},
		{"store.steampowered.com", false, pacedSite, []int{1240}},
		{"store.steampowered.com", true, regular, nil},
		{"cdn.steampowered.com", false, regular, nil},
		{"store.steampowered.com.example.org", false, regular, nil},
		{"cdn.vercel.com", false, regular, nil},
		{"vercel.app", false, regular, nil},
		{"vercel.com.example.org", false, regular, nil},
		{"x.com", true, short, []int{1, 2, 6}},
		{"www.instagram.com", true, short, []int{1, 2, 6}},
		{"www.instagram.com.example.org", false, regular, nil},
		{"static.cdninstagram.com", false, regular, nil},
		{"www.youtube.com", false, regular, nil},
	} {
		t.Run(tc.host, func(t *testing.T) {
			hello := firstHello(t, tc.host, tc.compact)
			tail := []byte{23, 3, 3, 0, 3, 10, 20, 30}
			_, mode, incomplete := frameHello(hello)
			if mode != tc.mode || incomplete {
				t.Fatalf("mode %d, incomplete %v", mode, incomplete)
			}
			output := new(siteCapture)
			c := recordConn{Conn: output}
			for _, part := range [][]byte{hello[:3], hello[3:9], append(bytes.Clone(hello[9:]), tail...), tail} {
				if n, err := c.Write(part); err != nil || n != len(part) {
					t.Fatalf("write failed %d %v", n, err)
				}
			}
			if len(output.ends) != len(tc.cuts)+2 || !slices.Equal(output.ends[:len(tc.cuts)], tc.cuts) {
				t.Fatalf("wrong pacing %v", output.ends)
			}
			wire := output.wire.Bytes()
			if (tc.host == "vercel.com" || tc.host == "store.steampowered.com") && !bytes.Equal(wire[:len(hello)], hello) {
				t.Fatal("paced record changed")
			}
			var payload []byte
			for len(wire) >= 5 && wire[0] == 22 {
				n := int(binary.BigEndian.Uint16(wire[3:5]))
				if n < 1 || n > len(wire)-5 || !bytes.Equal(hello[:3], wire[:3]) {
					t.Fatal("invalid TLS record")
				}
				payload = append(payload, wire[5:5+n]...)
				wire = wire[5+n:]
			}
			if !bytes.Equal(payload, hello[5:]) || !bytes.Equal(wire, bytes.Repeat(tail, 2)) {
				t.Fatal("handshake or subsequent data changed")
			}
		})
	}
}
