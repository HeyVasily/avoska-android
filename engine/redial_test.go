//go:build noassets

package engine

import (
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
)

// redialPair: a computer that cannot dial the phone (it knows the phone as
// "dynamic" and has no discovery), and a phone in the bridge that knows the
// computer by computerAddresses, with local discovery on a port nobody else
// announces on. Without startComputer the computer stays stopped.
func redialPair(t *testing.T, computerAddresses func(*node) []string, startComputer bool) *pair {
	t.Helper()
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	pc := p.peer.baseConfig(p.phone)
	setAddresses(&pc, p.phone, []string{"dynamic"})
	p.peer.writeConfig(pc)

	fc := p.phone.baseConfig(p.peer)
	fc.Options.LocalAnnEnabled = true
	fc.Options.LocalAnnPort = freeUDPPort(t)
	setAddresses(&fc, p.peer, computerAddresses(p.peer))
	p.phone.writeConfig(fc)
	t.Cleanup(func() {
		if t.Failed() {
			out, _ := os.ReadFile(filepath.Join(p.peer.home, "process.log"))
			t.Logf("computer log:\n%s", out)
		}
	})
	if startComputer {
		p.peer.startSubprocess()
	}
	startBridgeNetwork(t, p, `{"listenAddresses":["tcp://`+p.phone.bepAddr+`"],"discoveryServers":[],"relayServers":[]}`)
	return p
}

func (n *node) deviceAddresses(d *node) []string {
	n.t.Helper()
	var device config.DeviceConfiguration
	n.get("/rest/config/devices/"+d.id.String(), &device)
	return device.Addresses
}

// TestAnnounceKnownDialsTheRememberedAddress: a phone that knows the computer
// only as "dynamic" and hears no announcement connects once the bridge hands
// local discovery the remembered address, and the computer's configured
// addresses stay "dynamic". A relay and an unspecified address are skipped.
func TestAnnounceKnownDialsTheRememberedAddress(t *testing.T) {
	p := redialPair(t, func(*node) []string { return []string{"dynamic"} }, true)
	time.Sleep(2 * time.Second)
	if p.phone.connectedTo(p.peer) {
		t.Fatal("connected without an address")
	}
	known, _ := json.Marshal(map[string][]string{
		p.peer.id.String(): {"relay://127.0.0.1:1/?id=" + p.peer.id.String(), "tcp://0.0.0.0:1", "tcp://" + p.peer.bepAddr},
	})
	if err := bridge.AnnounceKnown(string(known)); err != nil {
		t.Fatal(err)
	}
	lag := waitFor(t, 30*time.Second, "connection to the remembered address", func() bool { return p.phone.connectedTo(p.peer) })
	if got := p.phone.deviceAddresses(p.peer); !slices.Equal(got, []string{"dynamic"}) {
		t.Fatalf("configured addresses %v, want [dynamic]", got)
	}
	result(t, "connected %v after the announcement", lag.Round(time.Millisecond))
}

// TestDialNowRedialsBeforeTheNextAttempt: a phone whose dial failed while the
// computer was down sleeps until its next attempt; DialNow connects it at once
// after the computer comes up. A connected computer is left alone, and a
// computer DialNow paused is resumed at the next start.
func TestDialNowRedialsBeforeTheNextAttempt(t *testing.T) {
	p := redialPair(t, func(c *node) []string { return []string{"tcp://" + c.bepAddr} }, false)
	// Syncthing's first dials come about 1, 3, 7, 15 and 31 seconds after the
	// start. Past the fifth, the next one is more than ten seconds away.
	time.Sleep(20 * time.Second)
	p.peer.startSubprocess()
	if p.phone.connectedTo(p.peer) {
		t.Fatal("connected before DialNow")
	}
	if err := bridge.DialNow(); err != nil {
		t.Fatal(err)
	}
	lag := waitFor(t, 5*time.Second, "connection after DialNow", func() bool { return p.phone.connectedTo(p.peer) })
	result(t, "connected %v after DialNow", lag.Round(time.Millisecond))

	since := p.phone.lastEventID()
	if err := bridge.DialNow(); err != nil {
		t.Fatal(err)
	}
	for _, e := range p.phone.events(since, time.Second) {
		if e.Type == "DevicePaused" || e.Type == "DeviceDisconnected" {
			t.Fatalf("DialNow with the computer connected: %s %s", e.Type, e.Data)
		}
	}
	if !p.phone.connectedTo(p.peer) {
		t.Fatal("DialNow dropped the connection")
	}
	// Syncthing may save the config while a computer is paused; a kill then
	// leaves config.xml saying so. The next start resumes it.
	if _, err := os.Stat(filepath.Join(p.phone.home, "dial-now-paused.json")); err != nil {
		t.Fatalf("DialNow left no record of the paused computer: %v", err)
	}
	p.phone.stop()
	fc := p.phone.baseConfig(p.peer)
	fc.Options.LocalAnnEnabled = true
	fc.Options.LocalAnnPort = freeUDPPort(t)
	device, _, _ := fc.Device(p.peer.id)
	device.Paused = true
	fc.SetDevice(device)
	p.phone.writeConfig(fc)
	startBridgeNetwork(t, p, `{"listenAddresses":["tcp://`+p.phone.bepAddr+`"],"discoveryServers":[],"relayServers":[]}`)
	var resumed config.DeviceConfiguration
	p.phone.get("/rest/config/devices/"+p.peer.id.String(), &resumed)
	if resumed.Paused {
		t.Fatal("the computer DialNow paused stays paused after a start")
	}
	if _, err := os.Stat(filepath.Join(p.phone.home, "dial-now-paused.json")); !os.IsNotExist(err) {
		t.Fatalf("record of paused computers after the start: %v", err)
	}
	waitFor(t, 30*time.Second, "connection after the start", func() bool { return p.phone.connectedTo(p.peer) })

	// A torn list names no device: the start resumes every paused one.
	p.phone.stop()
	fc.Options.LocalAnnPort = freeUDPPort(t)
	p.phone.writeConfig(fc)
	if err := os.WriteFile(filepath.Join(p.phone.home, "dial-now-paused.json"), []byte(`["`), 0o600); err != nil {
		t.Fatal(err)
	}
	startBridgeNetwork(t, p, `{"listenAddresses":["tcp://`+p.phone.bepAddr+`"],"discoveryServers":[],"relayServers":[]}`)
	p.phone.get("/rest/config/devices/"+p.peer.id.String(), &resumed)
	if resumed.Paused {
		t.Fatal("the computer stays paused after a start with a torn list")
	}
	if _, err := os.Stat(filepath.Join(p.phone.home, "dial-now-paused.json")); !os.IsNotExist(err) {
		t.Fatalf("torn list after the start: %v", err)
	}
}

// TestAnnounceKnownKeepsAFreshlyAnnouncedAddress: the computer announced a new
// address, as a LAN computer whose DHCP address changed does; a remembered old
// address neither replaces nor joins it, and the phone connects there at once.
func TestAnnounceKnownKeepsAFreshlyAnnouncedAddress(t *testing.T) {
	p := redialPair(t, func(*node) []string { return []string{"dynamic"} }, false)
	fresh := "tcp://" + p.peer.bepAddr
	stale := "tcp://" + freeAddr(t)
	var phoneCfg config.Configuration
	p.phone.get("/rest/config", &phoneCfg)
	sender, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer sender.Close()
	if _, err := sender.WriteToUDP(localAnnouncement(p.peer.id, fresh), &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: phoneCfg.Options.LocalAnnPort}); err != nil {
		t.Fatal(err)
	}
	discovered := func() []string {
		var cache map[string]struct {
			Addresses []string `json:"addresses"`
		}
		p.phone.get("/rest/system/discovery", &cache)
		return cache[p.peer.id.String()].Addresses
	}
	waitFor(t, 10*time.Second, "the computer's announcement", func() bool { return slices.Contains(discovered(), fresh) })
	known, _ := json.Marshal(map[string][]string{p.peer.id.String(): {stale}})
	if err := bridge.AnnounceKnown(string(known)); err != nil {
		t.Fatal(err)
	}
	// A loopback announcement lands within milliseconds; give it a second.
	time.Sleep(time.Second)
	if got := discovered(); !slices.Equal(got, []string{fresh}) {
		t.Fatalf("discovery has %v after the remembered address, want only %s", got, fresh)
	}
	p.peer.startSubprocess()
	if err := bridge.DialNow(); err != nil {
		t.Fatal(err)
	}
	lag := waitFor(t, 10*time.Second, "connection to the announced address", func() bool { return p.phone.connectedTo(p.peer) })
	result(t, "connected %v after the computer started", lag.Round(time.Millisecond))
}
