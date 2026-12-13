//go:build noassets

package engine

import (
	"net"
	"testing"
)

func TestLocalAnnouncementAppearsInDiscoveryCache(t *testing.T) {
	phone := newNode(t, "phone")
	computer := newNode(t, "computer")
	addr := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)}
	port := freeUDPPort(t)

	cfg := phone.baseConfig()
	cfg.Options.LocalAnnEnabled = true
	cfg.Options.LocalAnnPort = port
	phone.writeConfig(cfg)
	phone.startInProcess()

	address := "tcp://" + computer.bepAddr
	packet := localAnnouncement(computer.id, address)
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
