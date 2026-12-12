//go:build noassets

package engine

import (
	"encoding/binary"
	"net"
	"testing"

	"github.com/syncthing/syncthing/lib/discover"
	"google.golang.org/protobuf/encoding/protowire"
)

func TestLocalAnnouncementAppearsInDiscoveryCache(t *testing.T) {
	phone := newNode(t, "phone")
	computer := newNode(t, "computer")
	addr := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)}
	socket, err := net.ListenUDP("udp4", addr)
	if err != nil {
		t.Fatal(err)
	}
	port := socket.LocalAddr().(*net.UDPAddr).Port
	if err := socket.Close(); err != nil {
		t.Fatal(err)
	}

	cfg := phone.baseConfig()
	cfg.Options.LocalAnnEnabled = true
	cfg.Options.LocalAnnPort = port
	phone.writeConfig(cfg)
	phone.startInProcess()

	packet := binary.BigEndian.AppendUint32(nil, discover.Magic)
	packet = protowire.AppendBytes(protowire.AppendTag(packet, 1, protowire.BytesType), computer.id[:])
	address := "tcp://" + computer.bepAddr
	packet = protowire.AppendString(protowire.AppendTag(packet, 2, protowire.BytesType), address)
	sender, err := net.ListenUDP("udp4", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer sender.Close()
	waitFor(t, waitTimeout, "computer in local discovery cache", func() bool {
		if _, err := sender.WriteToUDP(packet, &net.UDPAddr{IP: addr.IP, Port: port}); err != nil {
			t.Fatal(err)
		}
		var cache map[string]struct{ Addresses []string }
		phone.get("/rest/system/discovery", &cache)
		addresses := cache[computer.id.String()].Addresses
		return len(addresses) == 1 && addresses[0] == address
	})
	waitFor(t, waitTimeout, "local discovery event", func() bool {
		for _, event := range phone.events(0, 0) {
			if event.Type == "DeviceDiscovered" {
				return true
			}
		}
		return false
	})
}
