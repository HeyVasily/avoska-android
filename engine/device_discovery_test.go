//go:build noassets

package engine

import (
	"net"
	"os"
	"path/filepath"
	"slices"
	"strings"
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

	// The packet the e2e harness sends: the test binary in announcement mode writes it.
	addresses := []string{"tcp://" + computer.bepAddr, "relay://127.0.0.1:22067/?id=" + phone.id.String()}
	file := filepath.Join(t.TempDir(), "announcement.bin")
	if rc := writeAnnouncement(file, computer.id.String()+" "+strings.Join(addresses, " ")); rc != 0 {
		t.Fatalf("announcement mode exited %d", rc)
	}
	packet, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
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
		return slices.Equal(cache[computer.id.String()].Addresses, addresses)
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
