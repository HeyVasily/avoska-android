//go:build noassets

package bridge

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"net"
	"slices"
	"sync"
	"time"

	"github.com/syncthing/syncthing/lib/beacon"
	"github.com/syncthing/syncthing/lib/discover"
	"github.com/syncthing/syncthing/lib/protocol"
	"google.golang.org/protobuf/encoding/protowire"
)

// probeCast is the part of Syncthing's lib/beacon the probe uses.
type probeCast interface {
	Serve(ctx context.Context) error
	Send(data []byte)
	Recv() ([]byte, net.Addr)
}

// newProbeCasts are Syncthing's own local discovery beacons on their default
// addresses (config.OptionsConfiguration LocalAnnPort and LocalAnnMCAddr);
// tests replace them.
var newProbeCasts = func() []probeCast {
	return []probeCast{beacon.NewBroadcast(21027), beacon.NewMulticast("[ff12::8384]:21027")}
}

var (
	probeMu sync.Mutex
	// probeStop ends the running probe; Start calls it, since both use port 21027.
	probeStop func()
)

// stopProbe ends a running probe and waits until its beacons are closed.
// Called with mu held.
func stopProbe() {
	probeMu.Lock()
	stop := probeStop
	probeMu.Unlock()
	if stop != nil {
		stop()
	}
}

// ProbeLocal listens for Syncthing's local discovery of the paired devices in
// devicesJSON (an array of device IDs) without starting Syncthing. It sends one
// announcement under a random device ID and instance ID, with no addresses, so
// a computer that hears it answers with its own announcement at once, and
// nothing identifies the phone. It returns once every paired device was heard
// or after timeoutMillis, with JSON mapping each device heard to the subnets of
// this phone's interfaces it was heard on. The beacons bind Syncthing's port,
// so it fails while Syncthing runs, and a Start ends it early.
func ProbeLocal(devicesJSON string, timeoutMillis int) (result string, err error) {
	defer recoverTo(&err)
	var ids []string
	if err := json.Unmarshal([]byte(devicesJSON), &ids); err != nil {
		return "", fmt.Errorf("devices: %w", err)
	}
	wanted := map[protocol.DeviceID]bool{}
	for _, s := range ids {
		id, err := protocol.DeviceIDFromString(s)
		if err != nil {
			return "", fmt.Errorf("device %q: %w", s, err)
		}
		wanted[id] = true
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMillis)*time.Millisecond)
	defer cancel()
	var wg sync.WaitGroup
	done := make(chan struct{})
	mu.Lock()
	if instance != nil {
		mu.Unlock()
		return "", ErrRunning
	}
	probeMu.Lock()
	if probeStop != nil {
		probeMu.Unlock()
		mu.Unlock()
		return "", fmt.Errorf("a probe is running")
	}
	probeStop = func() { cancel(); <-done }
	probeMu.Unlock()
	mu.Unlock()
	defer func() {
		probeMu.Lock()
		probeStop = nil
		probeMu.Unlock()
		close(done)
	}()
	heard := probe(ctx, &wg, wanted)
	// The beacons have closed their sockets once their services return.
	wg.Wait()
	out, err := json.Marshal(heard)
	return string(out), err
}

type heardAt struct {
	id  protocol.DeviceID
	src net.Addr
}

// probe runs the beacons until every wanted device was heard or ctx ends, and
// returns the subnets each device was heard on. wg covers the beacons.
func probe(ctx context.Context, wg *sync.WaitGroup, wanted map[protocol.DeviceID]bool) map[string][]string {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	announcement := probeAnnouncement()
	heard := make(chan heardAt, 16)
	for _, c := range newProbeCasts() {
		wg.Add(3)
		go func() { defer wg.Done(); _ = c.Serve(ctx) }()
		go func() {
			defer wg.Done()
			// Send blocks until the beacon's writer takes the packet, or the beacon stops.
			c.Send(announcement)
		}()
		go func() {
			defer wg.Done()
			for ctx.Err() == nil {
				data, src := c.Recv()
				if src == nil {
					continue
				}
				if id, ok := announcedID(data); ok && wanted[id] {
					select {
					case heard <- heardAt{id, src}:
					case <-ctx.Done():
					}
				}
			}
		}()
	}
	found := map[string][]string{}
	seen := map[protocol.DeviceID]bool{}
	for len(seen) < len(wanted) {
		select {
		case h := <-heard:
			seen[h.id] = true
			subnet := sourceSubnet(h.src)
			if list := found[h.id.String()]; !slices.Contains(list, subnet) {
				found[h.id.String()] = append(list, subnet)
			}
		case <-ctx.Done():
			return found
		}
	}
	return found
}

// probeAnnouncement is a local discovery packet (lib/discover/local.go) of a
// random device with a random instance ID and no addresses.
func probeAnnouncement() []byte {
	var id protocol.DeviceID
	_, _ = rand.Read(id[:])
	var instance [8]byte
	_, _ = rand.Read(instance[:])
	packet := localAnnouncement(id, nil)
	return protowire.AppendVarint(protowire.AppendTag(packet, 3, protowire.VarintType), binary.BigEndian.Uint64(instance[:])>>1)
}

// announcedID is the device of a local discovery packet; false for anything
// else, the previous protocol version included.
func announcedID(packet []byte) (protocol.DeviceID, bool) {
	if len(packet) < 4 || binary.BigEndian.Uint32(packet) != discover.Magic {
		return protocol.EmptyDeviceID, false
	}
	b := packet[4:]
	for len(b) > 0 {
		num, typ, n := protowire.ConsumeTag(b)
		if n < 0 {
			return protocol.EmptyDeviceID, false
		}
		b = b[n:]
		if num == 1 && typ == protowire.BytesType {
			v, n := protowire.ConsumeBytes(b)
			if n < 0 {
				return protocol.EmptyDeviceID, false
			}
			id, err := protocol.DeviceIDFromBytes(v)
			return id, err == nil
		}
		n = protowire.ConsumeFieldValue(num, typ, b)
		if n < 0 {
			return protocol.EmptyDeviceID, false
		}
		b = b[n:]
	}
	return protocol.EmptyDeviceID, false
}

// sourceSubnet is the subnet of this phone's interface that src is on, or src
// alone when no interface has it.
func sourceSubnet(src net.Addr) string {
	var ip net.IP
	switch a := src.(type) {
	case *net.UDPAddr:
		ip = a.IP
	default:
		host, _, err := net.SplitHostPort(src.String())
		if err != nil {
			return src.String()
		}
		ip = net.ParseIP(host)
	}
	if nets, err := interfaceAddrs(); err == nil {
		for _, n := range nets {
			if n.Contains(ip) {
				return (&net.IPNet{IP: n.IP.Mask(n.Mask), Mask: n.Mask}).String()
			}
		}
	}
	bits := 128
	if ip.To4() != nil {
		ip, bits = ip.To4(), 32
	}
	return (&net.IPNet{IP: ip, Mask: net.CIDRMask(bits, bits)}).String()
}
