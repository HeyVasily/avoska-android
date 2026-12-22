//go:build noassets

package bridge

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"net"
	"reflect"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
)

// loopbackCast is a beacon on a loopback UDP socket that sends to peer.
type loopbackCast struct {
	conn *net.UDPConn
	peer *net.UDPAddr
	stop chan struct{}
}

func newLoopbackCast(t *testing.T) *loopbackCast {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	return &loopbackCast{conn: conn, stop: make(chan struct{})}
}

func (c *loopbackCast) Serve(ctx context.Context) error {
	<-ctx.Done()
	c.conn.Close()
	close(c.stop)
	return ctx.Err()
}

func (c *loopbackCast) Send(data []byte) {
	if _, err := c.conn.WriteToUDP(data, c.peer); err != nil {
		<-c.stop
	}
}

func (c *loopbackCast) Recv() ([]byte, net.Addr) {
	buf := make([]byte, 1500)
	n, src, err := c.conn.ReadFromUDP(buf)
	if err != nil {
		return nil, nil
	}
	return buf[:n], src
}

// computer answers each announcement of a new device with its own packets,
// as Syncthing's local discovery does (recvAnnouncements, registerDevice).
func computer(t *testing.T, probeAddr *net.UDPAddr, replies ...[]byte) (*net.UDPAddr, chan []byte) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	got := make(chan []byte, 4)
	go func() {
		buf := make([]byte, 1500)
		for {
			n, _, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			got <- append([]byte(nil), buf[:n]...)
			for _, r := range replies {
				_, _ = conn.WriteToUDP(r, probeAddr)
			}
		}
	}()
	return conn.LocalAddr().(*net.UDPAddr), got
}

func withCasts(t *testing.T, casts ...probeCast) {
	saved := newProbeCasts
	newProbeCasts = func() []probeCast { return casts }
	t.Cleanup(func() { newProbeCasts = saved })
}

func deviceID(b byte) protocol.DeviceID {
	var id protocol.DeviceID
	for i := range id {
		id[i] = b
	}
	return id
}

func TestProbeHearsPairedComputersWithTheirSubnet(t *testing.T) {
	paired, other := deviceID(1), deviceID(2)
	cast := newLoopbackCast(t)
	reply := localAnnouncement(paired, []string{"tcp://0.0.0.0:22000"})
	wrongMagic := append(binary.BigEndian.AppendUint32(nil, 0x7D79BC40), reply[4:]...)
	cast.peer, _ = computer(t, cast.conn.LocalAddr().(*net.UDPAddr), localAnnouncement(other, nil), wrongMagic, reply)
	withCasts(t, cast)
	savedAddrs := interfaceAddrs
	interfaceAddrs = func() ([]*net.IPNet, error) {
		_, n, _ := net.ParseCIDR("127.0.0.0/8")
		return []*net.IPNet{n}, nil
	}
	t.Cleanup(func() { interfaceAddrs = savedAddrs })

	started := time.Now()
	out, err := ProbeLocal(`["`+paired.String()+`"]`, 10_000)
	if err != nil {
		t.Fatal(err)
	}
	var heard map[string][]string
	if err := json.Unmarshal([]byte(out), &heard); err != nil {
		t.Fatal(err)
	}
	if want := map[string][]string{paired.String(): {"127.0.0.0/8"}}; !reflect.DeepEqual(heard, want) {
		t.Fatalf("heard %v, want %v", heard, want)
	}
	// Every paired device heard: no wait for the timeout.
	if time.Since(started) > 5*time.Second {
		t.Fatalf("probe took %v", time.Since(started))
	}
}

func TestProbeAnnouncesARandomDeviceWithoutAddresses(t *testing.T) {
	cast := newLoopbackCast(t)
	var got chan []byte
	cast.peer, got = computer(t, cast.conn.LocalAddr().(*net.UDPAddr))
	withCasts(t, cast)
	out, err := ProbeLocal(`["`+deviceID(1).String()+`"]`, 300)
	if err != nil || out != "{}" {
		t.Fatalf("probe without an answer: %q %v", out, err)
	}
	first := <-got
	id, ok := announcedID(first)
	if !ok || id == deviceID(1) {
		t.Fatalf("announced %v %v", id, ok)
	}
	if again := probeAnnouncement(); reflect.DeepEqual(again, first) {
		t.Fatal("the same device ID twice")
	}
	if want := len(localAnnouncement(id, nil)); len(first) <= want || len(first) > want+11 {
		t.Fatalf("announcement %x carries more than the ID and the instance", first)
	}
}

func TestProbeRefusesWhileAProbeRunsAndStartEndsIt(t *testing.T) {
	cast := newLoopbackCast(t)
	cast.peer, _ = computer(t, cast.conn.LocalAddr().(*net.UDPAddr))
	withCasts(t, cast)
	done := make(chan error, 1)
	go func() { _, err := ProbeLocal(`["`+deviceID(1).String()+`"]`, 30_000); done <- err }()
	deadline := time.Now().Add(5 * time.Second)
	for {
		probeMu.Lock()
		running := probeStop != nil
		probeMu.Unlock()
		if running {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("probe did not start")
		}
		time.Sleep(10 * time.Millisecond)
	}
	if _, err := ProbeLocal(`[]`, 100); err == nil {
		t.Fatal("a second probe ran")
	}
	mu.Lock()
	stopProbe()
	mu.Unlock()
	select {
	case err := <-done:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("stopProbe did not end the probe")
	}
}
