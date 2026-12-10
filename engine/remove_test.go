//go:build noassets

package engine

import (
	"encoding/json"
	"net/http"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
)

func TestRemovedFolderDropsIndexAndIsOfferedAgain(t *testing.T) {
	defer setCloseTimeout(time.Second)()
	files := map[string][]byte{"one.bin": randomData(1, 1000), "two.bin": randomData(2, 1000)}
	p := newPair(t, pairOpts{files: files})
	path := "/rest/config/folders/" + folderID
	var folder config.FolderConfiguration
	p.phone.get(path, &folder)
	for range 2 {
		if err := p.phone.do(http.MethodDelete, path, nil, nil); err != nil {
			t.Fatal(err)
		}
	}
	if err := p.phone.do(http.MethodGet, "/rest/db/status?folder="+folderID, nil, nil); err == nil {
		t.Fatal("removed folder still has database status")
	}
	if p.phone.has(".stfolder") {
		t.Fatal("removed folder still has a marker")
	}
	offered := func() bool {
		var pending map[string]struct {
			OfferedBy map[string]json.RawMessage `json:"offeredBy"`
		}
		p.phone.get("/rest/cluster/pending/folders", &pending)
		_, found := pending[folderID].OfferedBy[p.peer.id.String()]
		return found
	}
	result(t, "offer present before restarting phone: %t", offered())
	p.phone.stop()
	p.phone.startInProcess()
	waitFor(t, waitTimeout, "the computer re-offers the removed folder", offered)
	folder.Paused = true
	if err := p.phone.do(http.MethodPut, path, folder, nil); err != nil {
		t.Fatal(err)
	}
	p.phone.setIgnoreAll()
	since := p.phone.lastEventID()
	p.phone.patchFolder(map[string]any{"paused": false})
	waitFor(t, waitTimeout, "full remote index after accepting again", func() bool {
		for _, ev := range p.phone.events(since, time.Second) {
			since = ev.ID
			if ev.Type != "RemoteIndexUpdated" || eventFolder(ev) != folderID {
				continue
			}
			var data struct{ Items int }
			if err := json.Unmarshal(ev.Data, &data); err != nil {
				t.Fatal(err)
			}
			if data.Items == len(files) {
				return true
			}
		}
		return false
	})
	assertOnlyIgnore(t, p.phone)
}
