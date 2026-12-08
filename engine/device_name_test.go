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
