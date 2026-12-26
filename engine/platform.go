package main

import (
	"context"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/logger"
	"golang.org/x/sys/unix"
	"io"
	"net"
	"net/netip"
	"os"
	"sync"
	"time"
)

// Android owns the interface, the user consent and all socket exemptions.
// No raw IP sockets, netlink route changes or privileged shell are needed.
type platform struct {
	fd     int
	bridge *net.UnixConn
	mu     sync.Mutex
}

func (p *platform) Initialize(adapter.NetworkManager) error { return nil }
func (p *platform) UsePlatformInterface() bool              { return true }
func (p *platform) OpenInterface(o *tun.Options, _ option.TunPlatformOptions) (tun.Tun, error) {
	if p.fd <= 0 {
		return nil, os.ErrInvalid
	}
	o.FileDescriptor = p.fd
	return tun.New(*o)
}
func (p *platform) ProcessPlatformOptions(option.TunPlatformOptions) error { return nil }
func (p *platform) UsePlatformAutoDetectInterfaceControl() bool            { return true }
func (p *platform) AutoDetectInterfaceControl(fd int) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.bridge == nil {
		return os.ErrClosed
	}
	if err := p.bridge.SetDeadline(time.Now().Add(4 * time.Second)); err != nil {
		return err
	}
	_, _, err := p.bridge.WriteMsgUnix([]byte{'P'}, unix.UnixRights(fd), nil)
	if err != nil {
		return err
	}
	var answer [1]byte
	if _, err = io.ReadFull(p.bridge, answer[:]); err != nil {
		return err
	}
	if answer[0] != 1 {
		return os.ErrPermission
	}
	return nil
}

// Network handovers are signalled over stdin by the Android network callback.
func (p *platform) UsePlatformDefaultInterfaceMonitor() bool { return true }
func (p *platform) CreateDefaultInterfaceMonitor(logger.Logger) tun.DefaultInterfaceMonitor {
	return nil
}
func (p *platform) UsePlatformNetworkInterfaces() bool                     { return false }
func (p *platform) NetworkInterfaces() ([]adapter.NetworkInterface, error) { return nil, os.ErrInvalid }
func (p *platform) UnderNetworkExtension() bool                            { return false }
func (p *platform) NetworkExtensionIncludeAllNetworks() bool               { return false }
func (p *platform) MyInterfaceAddress() []netip.Addr                       { return nil }
func (p *platform) ClearDNSCache()                                         {}
func (p *platform) RequestPermissionForWIFIState() error                   { return os.ErrPermission }
func (p *platform) ReadWIFIState(context.Context) adapter.WIFIState        { return adapter.WIFIState{} }
func (p *platform) UsePlatformWIFIMonitor() bool                           { return false }
func (p *platform) UsePlatformConnectionOwnerFinder() bool                 { return false }
func (p *platform) FindConnectionOwner(*adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	return nil, os.ErrInvalid
}
func (p *platform) UsePlatformNotification() bool                             { return false }
func (p *platform) SendNotification(*adapter.Notification) error              { return os.ErrInvalid }
func (p *platform) CancelNotification(string, int32) error                    { return nil }
func (p *platform) UsePlatformNeighborResolver() bool                         { return false }
func (p *platform) StartNeighborMonitor(adapter.NeighborUpdateListener) error { return os.ErrInvalid }
func (p *platform) CloseNeighborMonitor(adapter.NeighborUpdateListener) error { return nil }
func (p *platform) UsePlatformShell() bool                                    { return false }
func (p *platform) CheckPlatformShell() error                                 { return os.ErrPermission }
func (p *platform) OpenShellSession(*adapter.PlatformUser, string, []string, string, int32, int32) (adapter.ShellSession, error) {
	return nil, os.ErrPermission
}
func (p *platform) LookupUser(string) (*adapter.PlatformUser, error) { return nil, os.ErrPermission }
func (p *platform) LookupSFTPServer() (string, error)                { return "", os.ErrPermission }
func (p *platform) ReadSystemSSHHostKey() ([]byte, error)            { return nil, os.ErrPermission }
func (p *platform) TailscaleHostname() string                        { return "" }
func (p *platform) UsePlatformBridge() bool                          { return false }
func (p *platform) CreateBridge(adapter.BridgeOptions) (adapter.BridgeSession, error) {
	return nil, os.ErrInvalid
}
