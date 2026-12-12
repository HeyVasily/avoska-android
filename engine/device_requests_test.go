//go:build noassets

package engine

import (
	"encoding/json"
	"testing"
)

func TestDiallingComputerAppearsInPendingDevices(t *testing.T) {
	phone := newNode(t, "phone")
	computer := newNode(t, "computer")
	phone.writeConfig(phone.baseConfig())
	computerConfig := computer.baseConfig(phone)
	own, _, _ := computerConfig.Device(computer.id)
	own.Name = computer.name
	computerConfig.SetDevice(own)
	computer.writeConfig(computerConfig)

	phone.startInProcess()
	computer.startSubprocess()

	waitFor(t, waitTimeout, "incoming device request", func() bool {
		var pending map[string]map[string]any
		phone.get("/rest/cluster/pending/devices", &pending)
		request := pending[computer.id.String()]
		return request["name"] == computer.name
	})
	waitFor(t, waitTimeout, "pending device event", func() bool {
		for _, event := range phone.events(0, 0) {
			if event.Type == "PendingDevicesChanged" {
				return true
			}
		}
		return false
	})

	// Ignore follows Syncthing's GUI and saves the observed request into the config.
	var cfg map[string]json.RawMessage
	phone.get("/rest/config", &cfg)
	var pending map[string]map[string]any
	phone.get("/rest/cluster/pending/devices", &pending)
	request := pending[computer.id.String()]
	request["deviceID"] = computer.id.String()
	ignored, err := json.Marshal([]any{request})
	if err != nil {
		t.Fatal(err)
	}
	cfg["remoteIgnoredDevices"] = ignored
	if err := phone.do("PUT", "/rest/config", cfg, nil); err != nil {
		t.Fatal(err)
	}

	waitFor(t, waitTimeout, "ignored computer leaves pending requests", func() bool {
		pending := make(map[string]any)
		phone.get("/rest/cluster/pending/devices", &pending)
		_, found := pending[computer.id.String()]
		return !found
	})
}
