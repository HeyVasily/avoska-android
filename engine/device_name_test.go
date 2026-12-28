//go:build noassets

package engine

import (
	"os"
	"testing"

	"github.com/HeyVasily/avoska-android/engine/bridge"
)

func TestPendingDeviceAdvertisesPhoneName(t *testing.T) {
	hostname, err := os.Hostname()
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		stored string
		want   string
	}{
		{stored: "", want: "Travel phone"},
		{stored: hostname, want: "Travel phone"},
		{stored: "Custom name", want: "Custom name"},
	} {
		t.Run(tc.stored, func(t *testing.T) {
			phone := newNode(t, "phone")
			computer := newNode(t, "computer")
			cfg := phone.baseConfig(computer)
			own, _, _ := cfg.Device(phone.id)
			own.Name = tc.stored
			cfg.SetDevice(own)
			phone.writeConfig(cfg)
			computer.writeConfig(computer.baseConfig())

			computer.startSubprocess()
			if err := bridge.Start(phone.home, phone.bridgeNetwork(), "Travel phone"); err != nil {
				t.Fatal(err)
			}
			phone.usingBridge = true
			waitFor(t, waitTimeout, "computer sees the phone's name in its pending devices", func() bool {
				var pending map[string]struct{ Name string }
				computer.get("/rest/cluster/pending/devices", &pending)
				return pending[phone.id.String()].Name == tc.want
			})
		})
	}
}

// The app renames a computer by its name in the phone's config. The computer
// says its own name at every connection, which fills only an empty one.
func TestUserNameForAComputerSurvivesReconnectAndRestart(t *testing.T) {
	phone := newNode(t, "phone")
	computer := newNode(t, "computer")
	phoneConfig := phone.baseConfig(computer)
	peer, _, _ := phoneConfig.Device(computer.id)
	peer.Name = ""
	phoneConfig.SetDevice(peer)
	phone.writeConfig(phoneConfig)
	cfg := computer.baseConfig(phone)
	own, _, _ := cfg.Device(computer.id)
	own.Name = "Office PC"
	cfg.SetDevice(own)
	computer.writeConfig(cfg)
	computer.startSubprocess()

	start := func() {
		t.Helper()
		if err := bridge.Start(phone.home, phone.bridgeNetwork(), "Phone"); err != nil {
			t.Fatal(err)
		}
		phone.usingBridge = true
		phone.apiAddr, phone.apiKey = bridge.APIAddress(), bridge.APIKey()
		waitFor(t, waitTimeout, "the computer to connect", func() bool { return phone.connectedTo(computer) })
	}
	path := "/rest/config/devices/" + computer.id.String()
	name := func() string {
		var device struct{ Name string }
		phone.get(path, &device)
		return device.Name
	}
	rename := func(to string) {
		t.Helper()
		if err := phone.do("PATCH", path, map[string]string{"name": to}, nil); err != nil {
			t.Fatal(err)
		}
	}

	start()
	waitFor(t, waitTimeout, "the computer's own name", func() bool { return name() == "Office PC" })
	rename("Attic server")
	phone.stop()
	start()
	if got := name(); got != "Attic server" {
		t.Fatalf("after a restart the name is %q", got)
	}
	rename("")
	phone.stop()
	start()
	waitFor(t, waitTimeout, "the computer's own name again", func() bool { return name() == "Office PC" })
}
