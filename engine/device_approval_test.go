//go:build noassets

package engine

import (
	"encoding/json"
	"slices"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
)

// peerEvents returns the phone's events about the computer's connections, in
// order, as "type" or "type name" for a connection where the computer said
// its name.
func (n *node) peerEvents(computer *node) []string {
	n.t.Helper()
	var seen []string
	for _, e := range n.events(0, 0) {
		if e.Type != "DeviceConnected" && e.Type != "DeviceDisconnected" && e.Type != "ClusterConfigReceived" {
			continue
		}
		var data struct {
			ID         string `json:"id"`
			Device     string `json:"device"`
			DeviceName string `json:"deviceName"`
		}
		if err := json.Unmarshal(e.Data, &data); err != nil {
			n.t.Fatal(err)
		}
		if id := computer.id.String(); data.ID != id && data.Device != id {
			continue
		}
		name := e.Type
		if data.DeviceName != "" {
			name += " " + data.DeviceName
		}
		seen = append(seen, name)
	}
	return seen
}

// approvalPair: a phone that added a computer which does not know the phone.
// The phone dials the computer at listen; the computer runs if started.
func approvalPair(t *testing.T, listen func(*node) string, relays, started bool) *pair {
	t.Helper()
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	address := listen(p.peer)
	pc := p.peer.baseConfig()
	own, _, _ := pc.Device(p.peer.id)
	own.Name = p.peer.name
	pc.SetDevice(own)
	pc.Options.RawListenAddresses = []string{address}
	pc.Options.RelaysEnabled = relays
	p.peer.writeConfig(pc)
	fc := p.phone.baseConfig(p.peer)
	fc.Options.RelaysEnabled = relays
	setAddresses(&fc, p.peer, []string{address})
	p.phone.writeConfig(fc)
	if started {
		p.peer.startSubprocess()
	}
	p.phone.startInProcess()
	return p
}

func directAddress(n *node) string { return "tcp://" + n.bepAddr }

func (p *pair) approve(t *testing.T) {
	t.Helper()
	d := config.DeviceConfiguration{DeviceID: p.phone.id, Name: "phone", Addresses: []string{directAddress(p.phone)}}
	if err := p.peer.do("POST", "/rest/config/devices", d, nil); err != nil {
		t.Fatal(err)
	}
}

// waitRefused waits until a connection ended without a cluster configuration.
func (p *pair) waitRefused(t *testing.T) time.Duration {
	t.Helper()
	lag := waitFor(t, waitTimeout, "refused connection", func() bool {
		return slices.Contains(p.phone.peerEvents(p.peer), "DeviceDisconnected")
	})
	for i, e := range p.phone.peerEvents(p.peer) {
		if want := []string{"DeviceConnected", "DeviceDisconnected"}[i%2]; e != want {
			t.Fatalf("events of a computer that does not know the phone: %v", p.phone.peerEvents(p.peer))
		}
	}
	return lag
}

// TestUnapprovedComputerConnectsAndClosesWithoutAClusterConfiguration pins the
// signal of "Found. Waiting for approval": a computer that does not know the
// phone gives DeviceConnected without its name, then DeviceDisconnected. Once
// it adds the phone it says its name and sends its cluster configuration, also
// without a shared folder.
func TestUnapprovedComputerConnectsAndClosesWithoutAClusterConfiguration(t *testing.T) {
	p := approvalPair(t, directAddress, false, true)
	refused := p.waitRefused(t)
	p.approve(t)
	approved := waitFor(t, waitTimeout, "cluster configuration", func() bool {
		seen := p.phone.peerEvents(p.peer)
		return slices.Contains(seen, "DeviceConnected computer") && seen[len(seen)-1] == "ClusterConfigReceived"
	})
	result(t, "refused after %v, cluster configuration %v after the approval", refused.Round(time.Millisecond), approved.Round(time.Millisecond))
}

// TestUnapprovedComputerBehindARelay: the same pair of events over a relay.
func TestUnapprovedComputerBehindARelay(t *testing.T) {
	relay := startRelay(t).uri
	p := approvalPair(t, func(*node) string { return relay }, true, true)
	result(t, "refused after %v", p.waitRefused(t).Round(time.Millisecond))
}

// TestStoppedComputerGivesNoConnectionEvent: a failed dial is no answer.
func TestStoppedComputerGivesNoConnectionEvent(t *testing.T) {
	p := approvalPair(t, directAddress, false, false)
	waitFor(t, waitTimeout, "failed dial", func() bool {
		var status struct {
			LastDialStatus map[string]struct {
				Error *string `json:"error"`
			} `json:"lastDialStatus"`
		}
		p.phone.get("/rest/system/status", &status)
		return status.LastDialStatus[directAddress(p.peer)].Error != nil
	})
	if seen := p.phone.peerEvents(p.peer); len(seen) > 0 {
		t.Fatalf("events of a stopped computer: %v", seen)
	}
}
