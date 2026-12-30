package main

import (
	"context"
	_ "embed"
	"io"
	"strings"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

//go:embed payload/quic_initial_www_google_com.bin
var quicInitial []byte

// The QUIC sniffer and the exact built-in route must agree. Never derive a
// new destination from a hostname, a downloaded catalog or a client's packet.
func mediaQUICPeer(ctx context.Context, to M.Socksaddr) bool {
	meta := adapter.ContextFrom(ctx)
	if meta == nil || meta.Protocol != "quic" || to.Port != 443 || !to.Addr.Is4() {
		return false
	}
	switch strings.ToLower(strings.TrimSuffix(meta.Domain, ".")) {
	case "rr3---sn-8ph2xajvh-3ggl.googlevideo.com":
		return to.Addr.String() == "128.75.235.206"
	case "rr5---sn-8ph2xajvh-3ggl.googlevideo.com":
		return to.Addr.String() == "128.75.235.208"
	case "rr6---sn-8ph2xajvh-3ggl.googlevideo.com":
		return to.Addr.String() == "128.75.235.209"
	case "rr2---sn-8ph2xajvh-3ggs.googlevideo.com":
		return to.Addr.String() == "89.113.122.109"
	case "r7---sn-ug5onuxaxjvh-n8v6.googlevideo.com", "rr7---sn-ug5onuxaxjvh-n8v6.googlevideo.com":
		return to.Addr.String() == "188.43.61.146"
	}
	return false
}

// A single preparation per socket, before forwarding the client's datagrams.
// Direct YouTube and MASQUE use distinct sockets and the same bundled asset.
func prepareQUIC(ctx context.Context, write func([]byte) (int, error)) error {
	for range 6 {
		if err := ctx.Err(); err != nil {
			return err
		}
		if n, err := write(quicInitial); err != nil {
			return err
		} else if n != len(quicInitial) {
			return io.ErrShortWrite
		}
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-time.After(8 * time.Millisecond):
		return nil
	}
}
