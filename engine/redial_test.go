//go:build noassets

package engine

import (
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"strings"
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
// after the computer comes up. A connected computer is left alone, and the
// config on disk never says paused.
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
	// Syncthing writes config.xml at the earliest five seconds after a change.
	time.Sleep(6 * time.Second)
	saved, err := os.ReadFile(filepath.Join(p.phone.home, "config.xml"))
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(saved), "<paused>true</paused>") {
		t.Fatalf("config.xml has a paused device:\n%s", saved)
	}
}
