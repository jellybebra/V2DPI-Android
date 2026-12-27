package main

import (
	"errors"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/transport/internet"
	xgrpc "github.com/xtls/xray-core/transport/internet/grpc"
	"github.com/xtls/xray-core/transport/internet/splithttp"
)

type linkTransport struct {
	Type      string `json:"type"`
	Service   string `json:"service,omitempty"`
	Authority string `json:"authority,omitempty"`
	Path      string `json:"path,omitempty"`
	Host      string `json:"host,omitempty"`
	Mode      string `json:"mode,omitempty"`
}

// Xray's pooled HTTP and gRPC clients dial from their own contexts. The
// private system dialer consumes this process-local ID, never a kernel mark.
// A missing registration or a different destination always fails closed.
var transportID atomic.Int32
var transportDialers sync.Map

func (o linkTransport) configure(stream *internet.StreamConfig, id int32) error {
	var settings *serial.TypedMessage
	invalid := errors.New("invalid VLESS transport")
	for _, v := range []string{o.Service, o.Authority, o.Path, o.Host, o.Mode} {
		if len(v) > 8192 || strings.ContainsAny(v, "\r\n\x00") {
			return invalid
		}
	}
	switch o.Type {
	case "":
		if o != (linkTransport{}) {
			return invalid
		}
		return nil
	case "grpc":
		if o.Path != "" || o.Host != "" || (o.Mode != "multi" && o.Mode != "gun") {
			return invalid
		}
		stream.ProtocolName = "grpc"
		settings = serial.ToTypedMessage(&xgrpc.Config{ServiceName: o.Service, Authority: o.Authority, MultiMode: o.Mode == "multi"})
	case "xhttp":
		if o.Authority != "" || o.Service != "" {
			return invalid
		}
		switch o.Mode {
		case "auto", "stream-up", "stream-one", "packet-up":
		default:
			return invalid
		}
		stream.ProtocolName = "splithttp"
		settings = serial.ToTypedMessage(&splithttp.Config{
			Host: o.Host, Path: o.Path, Mode: o.Mode,
			Xmux: &splithttp.XmuxConfig{
				MaxConnections:   &splithttp.RangeConfig{From: 3, To: 3},
				HMaxRequestTimes: &splithttp.RangeConfig{From: 600, To: 900},
				HMaxReusableSecs: &splithttp.RangeConfig{From: 1800, To: 3000},
			},
		})
	default:
		return invalid
	}
	stream.SocketSettings = &internet.SocketConfig{Mark: id}
	stream.TransportSettings = []*internet.TransportConfig{{ProtocolName: stream.ProtocolName, Settings: settings}}
	return nil
}
