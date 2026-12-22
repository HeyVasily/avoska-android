//go:build noassets

package engine

import (
	"testing"

	"github.com/syncthing/syncthing/lib/config"
)

// TestBridgeDownloadPrefersLocalComputer: two computers hold the file, one
// linked directly on the local network and one through a relay. The direct one
// serves the whole file; the other one serves once it is the only one left.
func TestBridgeDownloadPrefersLocalComputer(t *testing.T) {
	relay := startRelay(t).uri
	files := map[string][]byte{"movie.mkv": randomData(51, 48<<20), "second.mkv": randomData(52, 4<<20)}
	near, far, phone := newNode(t, "near"), newNode(t, "far"), newNode(t, "phone")
	for name, data := range files {
		near.writeFile(name, data)
	}
	nearCfg := near.baseConfig(far, phone)
	near.folderConfig(&nearCfg, config.FolderTypeSendReceive, far, phone)
	setAddresses(&nearCfg, far, []string{"dynamic"})
	setAddresses(&nearCfg, phone, []string{"dynamic"})
	near.writeConfig(nearCfg)
	farCfg := far.baseConfig(near, phone)
	far.folderConfig(&farCfg, config.FolderTypeSendReceive, near, phone)
	setAddresses(&farCfg, phone, []string{"dynamic"})
	farCfg.Options.RelaysEnabled = true
	farCfg.Options.RawListenAddresses = []string{relay}
	far.writeConfig(farCfg)
	cfg := phone.baseConfig(near, far)
	cfg.Options.RelaysEnabled = true
	cfg.Options.ReconnectIntervalS = 5
	setAddresses(&cfg, far, []string{relay})
	appFolderSettings(phone.folderConfig(&cfg, config.FolderTypeReceiveOnly, near, far))
	phone.writeConfig(cfg)
	near.startSubprocess()
	near.scan()
	far.startSubprocess()
	waitFor(t, waitTimeout, "the second computer has the files", func() bool {
		c := near.completionOf(far)
		return c.Completion == 100 && c.NeedItems == 0 && c.RemoteState == "valid"
	})
	startBridgePhone(t, &pair{phone: phone, peer: near}, relay, false)
	phone.setIgnoreAll()
	phone.patchFolder(map[string]any{"paused": false})
	waitFor(t, waitTimeout, "a direct and a relayed computer with the whole list", func() bool {
		return phone.connectionsTo(near).onlyDirectLocal() && phone.connectionsTo(far).onlyRelay() &&
			phone.holdsAll(near, len(files)) && phone.holdsAll(far, len(files))
	})

	root := phone.downloadTempDir()
	nearBefore, farBefore := phone.bytesIn(near), phone.bytesIn(far)
	finishedDownload(t, startDownload(t, root, "movie.mkv"))
	assertFile(t, root, "movie.mkv", files["movie.mkv"])
	nearBytes, farBytes := phone.bytesIn(near)-nearBefore, phone.bytesIn(far)-farBefore
	result(t, "local computer sent %d bytes, relayed one %d", nearBytes, farBytes)
	// Less than one block (128 KiB) leaves room for protocol messages only.
	if nearBytes < 48<<20 || farBytes >= 128<<10 {
		t.Fatalf("local computer sent %d bytes and the relayed one %d", nearBytes, farBytes)
	}

	near.stop()
	waitFor(t, waitTimeout, "the local computer gone", func() bool { return !phone.connectedTo(near) })
	finishedDownload(t, startDownload(t, root, "second.mkv"))
	assertFile(t, root, "second.mkv", files["second.mkv"])
}

// holdsAll reports whether n has d's index of the folder with this many files.
func (n *node) holdsAll(d *node, files int) bool {
	var c struct {
		GlobalItems int `json:"globalItems"`
		NeedItems   int `json:"needItems"`
	}
	err := n.do("GET", "/rest/db/completion?folder="+folderID+"&device="+d.id.String(), nil, &c)
	return err == nil && c.GlobalItems == files && c.NeedItems == 0
}
