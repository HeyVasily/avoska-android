//go:build noassets

package engine

import (
	"net/url"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
)

// The phone learns that a computer paused a folder or stopped sharing it: each
// time a ClusterConfigReceived event comes after the state that
// /rest/db/completion then reports. The app asks after each such event.
func TestRemoteFolderState(t *testing.T) {
	p := newPair(t, pairOpts{files: map[string][]byte{"a.bin": randomData(1, 1000)}})
	if s := p.phone.completionOf(p.peer).RemoteState; s != "valid" {
		t.Fatalf("a shared folder is %q", s)
	}
	for _, step := range []struct {
		state  string
		change func()
	}{
		{"paused", func() { p.peer.patchFolder(map[string]any{"paused": true}) }},
		{"valid", func() { p.peer.patchFolder(map[string]any{"paused": false}) }},
		{"notSharing", func() { p.peer.shareFolderWith() }},
		{"valid", func() { p.peer.shareFolderWith(p.phone) }},
	} {
		since := p.phone.lastEventID()
		step.change()
		waitFor(t, waitTimeout, "an event after which the folder is "+step.state, func() bool {
			for _, ev := range p.phone.events(since, time.Second) {
				since = ev.ID
				if ev.Type == "ClusterConfigReceived" && p.phone.completionOf(p.peer).RemoteState == step.state {
					return true
				}
			}
			return false
		})
	}
}

// shareFolderWith replaces the devices the node shares the folder with.
func (n *node) shareFolderWith(others ...*node) {
	n.t.Helper()
	devices := []config.FolderDeviceConfiguration{{DeviceID: n.id}}
	for _, o := range others {
		devices = append(devices, config.FolderDeviceConfiguration{DeviceID: o.id})
	}
	if err := n.do("PATCH", "/rest/config/folders/"+url.PathEscape(folderID), map[string]any{"devices": devices}, nil); err != nil {
		n.t.Fatal(err)
	}
}
