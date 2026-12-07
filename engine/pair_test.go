//go:build noassets

package engine

import (
	"encoding/json"
	"testing"
	"time"
)

// TestPairIndexesWithoutDownloading checks that pairing exposes the peer's
// index while the phone's shared folder stays empty under "*".
func TestPairIndexesWithoutDownloading(t *testing.T) {
	a, b := randomData(1, 300_000), randomData(2, 300_000)
	t0 := time.Now()
	p := newPair(t, pairOpts{files: map[string][]byte{"a.bin": a, "dir/b.bin": b}})
	result(t, "pair and first index in %v", time.Since(t0).Round(time.Millisecond))

	var browse []map[string]any
	p.phone.get("/rest/db/browse?folder="+folderID+"&levels=2", &browse)
	if len(browse) != 2 {
		t.Fatalf("browse shows %d top-level entries under \"*\", want 2: %v", len(browse), browse)
	}

	waitFor(t, waitTimeout, "folder idle under *", p.phone.synced)
	lag := waitPeerIndex(t, p, "computer sees the phone as up to date", func(c completion) bool {
		return c.Completion == 100 && c.NeedBytes == 0 && c.NeedItems == 0 && c.NeedDeletes == 0
	})
	assertOnlyIgnore(t, p.phone)
	result(t, "computer saw the phone at 100%% under * after %v", lag.Round(time.Millisecond))
}

// An empty share has no remote index event to tell the app when to stop
// waiting. The first file demonstrates that the event reader sees the index.
func TestFirstRemoteIndexEvent(t *testing.T) {
	p := newPair(t, pairOpts{phoneBridge: true})
	waitFor(t, waitTimeout, "empty folder is shared with the phone", func() bool {
		return p.peer.completionOf(p.phone).RemoteState == "valid"
	})
	var browse []map[string]any
	p.phone.get("/rest/db/browse?folder="+folderID, &browse)
	if len(browse) != 0 {
		t.Fatalf("empty folder has %d entries", len(browse))
	}

	p.peerUpdate(map[string][]byte{"first.bin": randomData(1, 1000)})
	since := 0
	waitFor(t, waitTimeout, "first nonempty remote index", func() bool {
		for _, ev := range p.phone.events(since, time.Second) {
			since = ev.ID
			if ev.Type != "RemoteIndexUpdated" || eventFolder(ev) != folderID {
				continue
			}
			var data struct{ Items int }
			if err := json.Unmarshal(ev.Data, &data); err != nil {
				t.Fatal(err)
			}
			if data.Items == 0 {
				t.Fatalf("empty folder raised RemoteIndexUpdated: %s", ev.Data)
			}
			return true
		}
		return false
	})
}
