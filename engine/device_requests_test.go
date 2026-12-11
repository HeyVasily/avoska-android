//go:build noassets

package engine

import "testing"

func TestDiallingComputerAppearsInPendingDevices(t *testing.T) {
	phone := newNode(t, "phone")
	computer := newNode(t, "computer")
	phone.writeConfig(phone.baseConfig())
	cfg := computer.baseConfig(phone)
	own, _, _ := cfg.Device(computer.id)
	own.Name = computer.name
	cfg.SetDevice(own)
	computer.writeConfig(cfg)

	phone.startInProcess()
	computer.startSubprocess()

	waitFor(t, waitTimeout, "incoming device request", func() bool {
		var pending map[string]map[string]any
		phone.get("/rest/cluster/pending/devices", &pending)
		request := pending[computer.id.String()]
		return request["name"] == computer.name
	})
	var events []event
	phone.get("/rest/events?timeout=0", &events)
	for _, e := range events {
		if e.Type == "PendingDevicesChanged" {
			return
		}
	}
	t.Fatal("missing PendingDevicesChanged event")
}
