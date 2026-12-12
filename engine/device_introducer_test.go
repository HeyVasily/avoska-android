//go:build noassets

package engine

import (
	"testing"

	"github.com/syncthing/syncthing/lib/config"
)

func TestIntroducerAddsAnotherComputer(t *testing.T) {
	other := newNode(t, "other computer")
	p := newPair(t, pairOpts{
		phoneBridge: true,
		peerCfg: func(cfg *config.Configuration, folder *config.FolderConfiguration) {
			d := cfg.Defaults.Device.Copy()
			d.DeviceID = other.id
			d.Name = other.name
			d.Addresses = []string{"tcp://" + other.bepAddr}
			cfg.SetDevice(d)
			folder.Devices = append(folder.Devices, config.FolderDeviceConfiguration{DeviceID: other.id})
		},
	})
	var before config.Configuration
	p.phone.get("/rest/config", &before)
	if _, _, found := before.Device(other.id); found {
		t.Fatal("phone already knows the other computer")
	}

	if err := p.phone.do("PATCH", "/rest/config/devices/"+p.peer.id.String(), map[string]bool{"introducer": true}, nil); err != nil {
		t.Fatal(err)
	}
	// The next ClusterConfig from the introducer carries its folder peers.
	p.peer.stop()
	p.peer.startSubprocess()
	waitFor(t, waitTimeout, "other computer introduced to the phone", func() bool {
		var cfg config.Configuration
		p.phone.get("/rest/config", &cfg)
		d, _, found := cfg.Device(other.id)
		f, _, shared := cfg.Folder(folderID)
		if !found || d.IntroducedBy != p.peer.id || !shared {
			return false
		}
		for _, peer := range f.Devices {
			if peer.DeviceID == other.id && peer.IntroducedBy == p.peer.id {
				return true
			}
		}
		return false
	})
}
