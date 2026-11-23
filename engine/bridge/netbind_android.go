//go:build android && noassets

package bridge

// Spike: bind every socket Go creates to one Android Network, with no change
// to Syncthing. Go's net package creates all its sockets through the
// package variable net.socketFunc (a test hook, syscall.Socket by default);
// replacing it through go:linkname (allowed by -checklinkname=0, which the
// build already passes) lets each new AF_INET/AF_INET6 socket be marked with
// android_setsocknetwork before it binds or connects. DNS goes through the
// cgo resolver on Android (bionic getaddrinfo), which follows the process
// network set by android_setprocnetwork. ConnectivityManager's
// bindProcessToNetwork alone does not reach Go sockets: bionic marks only
// sockets that libc's connect() creates, and Go uses raw system calls.

/*
#cgo LDFLAGS: -landroid
#include <android/multinetwork.h>
#include <errno.h>

static int bind_socket(net_handle_t h, int fd) { return android_setsocknetwork(h, fd) == 0 ? 0 : errno; }
static int bind_process(net_handle_t h) { return android_setprocnetwork(h) == 0 ? 0 : errno; }
*/
import "C"

import (
	"context"
	"fmt"
	"net"
	"sync/atomic"
	"syscall"
	"time"
	_ "unsafe" // go:linkname

	"github.com/syncthing/syncthing/lib/dialer"
)

//go:linkname netSocketFunc net.socketFunc
var netSocketFunc func(int, int, int) (int, error)

// boundNetwork is the Network handle new sockets are bound to; 0 is none.
var boundNetwork atomic.Uint64

func init() {
	orig := netSocketFunc
	netSocketFunc = func(family, sotype, proto int) (int, error) {
		fd, err := orig(family, sotype, proto)
		if err != nil {
			return fd, err
		}
		h := boundNetwork.Load()
		if h != 0 && (family == syscall.AF_INET || family == syscall.AF_INET6) {
			if e := C.bind_socket(C.net_handle_t(h), C.int(fd)); e != 0 {
				syscall.Close(fd)
				return -1, syscall.Errno(e)
			}
		}
		return fd, nil
	}
}

// BindNetwork binds every socket Go opens from now on, and the process's DNS
// lookups, to the Android Network with this handle (Network.getNetworkHandle);
// 0 removes the binding. Sockets that are already open keep their network.
// The socket binding applies even if the DNS binding fails, whose error is
// returned.
func BindNetwork(handle int64) (err error) {
	defer recoverTo(&err)
	boundNetwork.Store(uint64(handle))
	if e := C.bind_process(C.net_handle_t(handle)); e != 0 {
		return fmt.Errorf("android_setprocnetwork: %w", syscall.Errno(e))
	}
	return nil
}

// SpikeDial opens one socket the way Syncthing does and reports its local
// address and SO_MARK, whose low 16 bits are the netId of the network the
// socket is bound to and bit 16 marks an explicit choice. kind is "tcp"
// (Syncthing's dialer, as for relays, discovery and TCP connections), "udp"
// (a connected UDP socket) or "udp-listen" (an unconnected one, as for QUIC).
func SpikeDial(kind, addr string, timeoutMs int64) (res string, err error) {
	defer recoverTo(&err)
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	var c interface {
		LocalAddr() net.Addr
		Close() error
		SyscallConn() (syscall.RawConn, error)
	}
	switch kind {
	case "tcp":
		conn, err := dialer.DialContext(ctx, "tcp", addr)
		if err != nil {
			return "", err
		}
		tc, ok := conn.(*net.TCPConn)
		if !ok {
			conn.Close()
			return "", fmt.Errorf("unexpected %T", conn)
		}
		c = tc
	case "udp":
		conn, err := (&net.Dialer{}).DialContext(ctx, "udp", addr)
		if err != nil {
			return "", err
		}
		c = conn.(*net.UDPConn)
	case "udp-listen":
		conn, err := net.ListenPacket("udp", ":0")
		if err != nil {
			return "", err
		}
		c = conn.(*net.UDPConn)
	default:
		return "", fmt.Errorf("unknown kind %q", kind)
	}
	defer c.Close()
	rc, err := c.SyscallConn()
	if err != nil {
		return "", err
	}
	var mark int
	var serr error
	if err := rc.Control(func(fd uintptr) {
		mark, serr = syscall.GetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_MARK)
	}); err != nil {
		return "", err
	}
	if serr != nil {
		return "", serr
	}
	return fmt.Sprintf("local=%s mark=0x%x", c.LocalAddr(), mark), nil
}
