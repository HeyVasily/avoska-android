//go:build noassets

package bridge

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
)

// A relayed provider that appears during a local-only download gets no
// block request; the local provider serves the whole file. Without the
// policy the same provider takes part, so it was offered.
func TestSchedulerSendsNoRequestToARefusedProvider(t *testing.T) {
	for _, localOnly := range []bool{false, true} {
		schedulerFixture(t, []fakeFile{{name: "movie", count: 64}}, func(s *schedulerTest) {
			relayed := peerH
			s.providers = func(string) []protocol.DeviceID {
				if time.Since(s.started) < 100*time.Millisecond {
					return []protocol.DeviceID{peerP}
				}
				return []protocol.DeviceID{peerP, relayed}
			}
			s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
				return s.serveAfter(ctx, req, 50*time.Millisecond)
			}
			if localOnly {
				s.job.allowPeer = func(id protocol.DeviceID) bool { return id != relayed }
			}
			s.start()
			if err := s.finishBy(10 * time.Second); err != nil {
				t.Fatal(err)
			}
			s.assertPublished("movie")
			relayedReads := 0
			for _, read := range s.snapshot() {
				if read.peer == relayed {
					relayedReads++
				}
			}
			if localOnly && relayedReads != 0 {
				t.Fatalf("%d blocks requested from the refused provider", relayedReads)
			}
			if !localOnly && relayedReads == 0 {
				t.Fatal("the relayed provider was never used without the policy")
			}
		})
	}
}

// With only a refused provider the download waits without requests, and
// continues once the provider qualifies.
func TestSchedulerWaitsWhileNoProviderIsAllowed(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 4}}, func(s *schedulerTest) {
		var allowed atomic.Bool
		s.job.allowPeer = func(protocol.DeviceID) bool { return allowed.Load() }
		s.start()
		s.advance(5 * time.Second)
		if reads := s.snapshot(); len(reads) != 0 || s.progress() != 0 {
			t.Fatalf("%d requests and %d bytes while no provider was allowed", len(reads), s.progress())
		}
		allowed.Store(true)
		if err := s.finishBy(5 * time.Second); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
	})
}

func TestParseLocalLinks(t *testing.T) {
	a, b, c, d := protocol.DeviceID{1}, protocol.DeviceID{2}, protocol.DeviceID{3}, protocol.DeviceID{4}
	body := `{"connections":{
	  "` + a.String() + `":{"connected":true,"primary":{"type":"tcp-client","isLocal":true},
	    "secondary":[{"type":"quic-client","isLocal":true}]},
	  "` + b.String() + `":{"connected":true,"primary":{"type":"tcp-client","isLocal":true},
	    "secondary":[{"type":"relay-client","isLocal":false}]},
	  "` + c.String() + `":{"connected":true,"primary":{"type":"relay-client","isLocal":false}},
	  "` + d.String() + `":{"connected":false,"primary":{"isLocal":true}}},
	 "total":{}}`
	local, err := parseLocalLinks([]byte(body))
	if err != nil {
		t.Fatal(err)
	}
	if !local[a] || local[b] || local[c] || local[d] {
		t.Fatalf("local links %v, want only %v", local, a)
	}
}

func TestLocalLinksRereadAfterEventsAndAge(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		peer := protocol.DeviceID{1}
		reads := 0
		answer := map[protocol.DeviceID]bool{peer: false}
		var fail error
		l := localLinks{read: func() (map[protocol.DeviceID]bool, error) {
			reads++
			return answer, fail
		}}
		if l.isLocal(peer) || l.isLocal(peer) || reads != 1 {
			t.Fatalf("first checks: %d readings", reads)
		}
		answer = map[protocol.DeviceID]bool{peer: true}
		l.invalidate()
		if !l.isLocal(peer) || reads != 2 {
			t.Fatalf("after a connection event: %d readings", reads)
		}
		answer = map[protocol.DeviceID]bool{peer: false}
		time.Sleep(linksMaxAge)
		if l.isLocal(peer) || reads != 3 {
			t.Fatalf("after %v: %d readings", linksMaxAge, reads)
		}
		fail = errors.New("REST unavailable")
		answer = map[protocol.DeviceID]bool{peer: true}
		l.invalidate()
		if l.isLocal(peer) || l.isLocal(peer) || reads != 4 {
			t.Fatalf("a failed reading must refuse once: %d readings", reads)
		}
	})
}
