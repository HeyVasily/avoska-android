//go:build noassets

package engine

import (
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
