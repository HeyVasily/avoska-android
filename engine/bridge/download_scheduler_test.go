//go:build noassets

package bridge

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/syncthing/syncthing/lib/model"
	"github.com/syncthing/syncthing/lib/protocol"
	"golang.org/x/sys/unix"
)

var (
	peerP = protocol.DeviceID{1}
	peerH = protocol.DeviceID{2}
	peerB = protocol.DeviceID{3}
)

const fakeBlockSize = 128

type fakeFile struct {
	name  string
	count int
	sizes []int
}

type fakeRequest struct {
	name      string
	peer      protocol.DeviceID
	block     int
	number    int
	at, end   time.Duration
	cancelled bool
	returned  bool
}

type fakeProbe struct {
	name string
	at   time.Duration
}

type schedulerTest struct {
	t         *testing.T
	started   time.Time
	root      *os.Root
	stage     string
	job       downloadJob
	files     []protocol.FileInfo
	index     map[string]protocol.FileInfo
	content   map[string][][]byte
	lookup    func(string) (protocol.FileInfo, bool)
	providers func(string) []protocol.DeviceID
	connected func() bool
	reply     func(context.Context, fakeRequest) ([]byte, error)
	writeAt   downloadWriter
	cancel    context.CancelFunc
	done      chan struct{}
	err       error

	mu           sync.Mutex
	reads        []fakeRequest
	probes       []fakeProbe
	active       map[protocol.DeviceID]struct{ requests, bytes int }
	peakRequests map[protocol.DeviceID]int
	peakParts    int
}

func schedulerFixture(t *testing.T, files []fakeFile, test func(*schedulerTest)) {
	t.Helper()
	synctest.Test(t, func(t *testing.T) {
		root, err := os.OpenRoot(t.TempDir())
		if err != nil {
			t.Fatal(err)
		}
		defer root.Close()
		sessionCtx, stopSession := context.WithCancel(context.Background())
		s := &schedulerTest{
			t: t, started: time.Now(), root: root, stage: stagingDir(root.Name()),
			index: make(map[string]protocol.FileInfo), content: make(map[string][][]byte),
			done: make(chan struct{}), active: make(map[protocol.DeviceID]struct{ requests, bytes int }),
			peakRequests: make(map[protocol.DeviceID]int),
		}
		s.job.session = &downloadSession{ctx: sessionCtx}
		defer func() {
			stopSession()
			s.job.session.reads.Wait()
		}()
		for n, file := range files {
			sizes := file.sizes
			if sizes == nil {
				sizes = make([]int, file.count)
				for i := range sizes {
					sizes[i] = fakeBlockSize
				}
			}
			data := make([][]byte, len(sizes))
			for i, size := range sizes {
				data[i] = bytes.Repeat([]byte{byte(n + i + 1)}, size)
			}
			info := testFile(data...)
			info.Name = file.name
			info.ModifiedS = 1700000000
			s.files = append(s.files, info)
			s.index[file.name], s.content[file.name] = info, data
			s.job.progress.Files = append(s.job.progress.Files, fileProgress{Name: file.name, BytesTotal: info.Size})
			s.job.progress.BytesTotal += info.Size
		}
		s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerP} }
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			return s.serveAfter(ctx, req, time.Millisecond)
		}
		defer func() {
			if s.cancel != nil {
				s.cancel()
				<-s.done
			}
		}()
		test(s)
	})
}

func (s *schedulerTest) start() {
	ctx, cancel := context.WithCancel(context.Background())
	s.cancel = cancel
	go func() {
		if s.writeAt == nil {
			s.err = s.job.downloadFiles(ctx, s, "media", s.root, s.files)
		} else {
			s.err = s.job.downloadWithWriter(ctx, s, "media", s.root, s.files, s.writeAt)
		}
		s.job.mu.Lock()
		s.job.recordDownloadResult(s.err)
		s.job.mu.Unlock()
		close(s.done)
	}()
}

func (s *schedulerTest) GlobalFileInfo(_, name string) (protocol.FileInfo, bool, error) {
	if s.lookup != nil {
		fi, ok := s.lookup(name)
		return fi, ok, nil
	}
	fi, ok := s.index[name]
	return fi, ok, nil
}

func (s *schedulerTest) BlockAvailability(_ string, fi protocol.FileInfo, _ protocol.BlockInfo) ([]model.Availability, error) {
	s.mu.Lock()
	s.probes = append(s.probes, fakeProbe{fi.Name, time.Since(s.started)})
	s.mu.Unlock()
	var available []model.Availability
	for _, peer := range s.providers(fi.Name) {
		available = append(available, model.Availability{ID: peer})
	}
	return available, nil
}

func (s *schedulerTest) IsConnectedTo(protocol.DeviceID) bool {
	return s.connected == nil || s.connected()
}

func (s *schedulerTest) DownloadBlock(ctx context.Context, peer protocol.DeviceID, _ string, name string, i int, block protocol.BlockInfo, temporary bool) ([]byte, error) {
	s.mu.Lock()
	req := fakeRequest{name: name, peer: peer, block: i, at: time.Since(s.started), number: 1}
	for _, prev := range s.reads {
		if prev.name == name && prev.peer == peer && prev.block == i {
			req.number++
			if !prev.returned {
				s.t.Errorf("parallel reads of %s/%d from the same peer", name, i)
			}
		}
	}
	pos := len(s.reads)
	s.reads = append(s.reads, req)
	window := s.active[peer]
	window.requests++
	window.bytes += block.Size
	s.active[peer] = window
	s.peakRequests[peer] = max(s.peakRequests[peer], window.requests)
	s.peakParts = max(s.peakParts, s.openParts())
	s.mu.Unlock()
	if temporary || window.requests > 8 || window.bytes > 32<<20 {
		s.t.Errorf("request for %s/%d exceeds peer window: temporary=%v, requests=%d, bytes=%d",
			name, i, temporary, window.requests, window.bytes)
	}

	data, err := s.reply(ctx, req)
	s.mu.Lock()
	window = s.active[peer]
	window.requests--
	window.bytes -= block.Size
	s.active[peer] = window
	s.reads[pos].end = time.Since(s.started)
	s.reads[pos].cancelled = ctx.Err() != nil
	s.reads[pos].returned = true
	s.mu.Unlock()
	return data, err
}

func (s *schedulerTest) serveAfter(ctx context.Context, r fakeRequest, delay time.Duration) ([]byte, error) {
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case <-time.After(delay):
		return s.content[r.name][r.block], nil
	}
}

func silent(ctx context.Context) ([]byte, error) {
	<-ctx.Done()
	return nil, ctx.Err()
}

func (s *schedulerTest) openParts() int {
	entries, err := os.ReadDir("/proc/self/fd")
	if err != nil {
		s.t.Errorf("read process descriptors: %v", err)
		return -1
	}
	count := 0
	for _, entry := range entries {
		path, err := os.Readlink(filepath.Join("/proc/self/fd", entry.Name()))
		if err == nil && strings.HasPrefix(path, s.stage+"/") && strings.HasSuffix(path, ".part") {
			count++
		}
	}
	return count
}

func (s *schedulerTest) advance(d time.Duration) {
	s.t.Helper()
	time.Sleep(d)
	synctest.Wait()
}

func (s *schedulerTest) finishBy(d time.Duration) error {
	s.t.Helper()
	select {
	case <-s.done:
		return s.err
	case <-time.After(d):
		// Let ready events at the deadline reach the scheduler.
		synctest.Wait()
		select {
		case <-s.done:
			return s.err
		default:
			s.t.Fatalf("job still running at %v", time.Since(s.started))
			return nil
		}
	}
}

func (s *schedulerTest) assertPublished(name string) {
	s.t.Helper()
	want := bytes.Join(s.content[name], nil)
	got, err := s.root.ReadFile(name)
	if err != nil || !bytes.Equal(got, want) {
		s.t.Fatalf("%s not published with verified bytes: %v, got %d bytes, want %d", name, err, len(got), len(want))
	}
}

func (s *schedulerTest) snapshot() []fakeRequest {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]fakeRequest(nil), s.reads...)
}

func (s *schedulerTest) progress() int64 {
	s.job.mu.Lock()
	defer s.job.mu.Unlock()
	return s.job.progress.BytesDone
}

func offlineFiles(n, blocks int) []fakeFile {
	files := make([]fakeFile, 0, n+1)
	for i := range n {
		files = append(files, fakeFile{name: fmt.Sprintf("offline-%d", i), count: blocks})
	}
	return append(files, fakeFile{name: "available", count: 1})
}

func TestSchedulerProbesPastUnavailableFiles(t *testing.T) {
	schedulerFixture(t, offlineFiles(200, 1), func(s *schedulerTest) {
		s.providers = func(name string) []protocol.DeviceID {
			if name == "available" {
				return []protocol.DeviceID{peerH}
			}
			return nil
		}
		s.start()
		s.advance(time.Second)
		s.assertPublished("available")
		entries, err := os.ReadDir(s.stage)
		if err != nil || len(entries) != 0 {
			t.Fatalf("offline files left staging artifacts: %v, %v", entries, err)
		}
		s.mu.Lock()
		defer s.mu.Unlock()
		counts := make(map[int64]int)
		for _, probe := range s.probes {
			if probe.name != "available" {
				bucket := int64(probe.at / peerRetryDelay)
				counts[bucket]++
				if counts[bucket] > 64 {
					t.Fatalf("probe budget exceeded at %v: %d", probe.at, counts[bucket])
				}
			}
		}
		if len(s.reads) != 1 || s.reads[0].name != "available" {
			t.Fatalf("expected one read of the available file: %+v", s.reads)
		}
	})
}

func TestSchedulerWaitsForInitialProvider(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
		s.providers = func(string) []protocol.DeviceID {
			if time.Since(s.started) < 3*time.Second {
				return nil
			}
			return []protocol.DeviceID{peerP}
		}
		s.start()
		if err := s.finishBy(3250 * time.Millisecond); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
		reads := s.snapshot()
		if len(reads) != 1 || reads[0].at < 3*time.Second {
			t.Fatalf("unexpected reads while availability changed: %+v", reads)
		}
	})
}

func TestSchedulerSlowSingleProvider(t *testing.T) {
	for _, duration := range []time.Duration{43 * time.Second, 12 * time.Minute} {
		t.Run(duration.String(), func(t *testing.T) {
			schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
				s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) { return s.serveAfter(ctx, req, duration) }
				s.start()
				if err := s.finishBy(duration + peerRetryDelay); err != nil {
					t.Fatal(err)
				}
				s.assertPublished("movie")
				reads := s.snapshot()
				if len(reads) != 1 || reads[0].cancelled || reads[0].end-reads[0].at != duration {
					t.Fatalf("slow read was interrupted or repeated: %+v", reads)
				}
			})
		})
	}
}

func TestSchedulerCheckpointsWhileAnotherBlockHangs(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 2}}, func(s *schedulerTest) {
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.block == 1 {
				return silent(ctx)
			}
			return s.serveAfter(ctx, req, time.Millisecond)
		}
		s.start()
		s.advance(time.Second)
		_, bitmap := stagingNames("media", "movie")
		data, err := os.ReadFile(filepath.Join(s.stage, bitmap))
		var saved verifiedBlocks
		if err != nil || json.Unmarshal(data, &saved) != nil || len(saved.Bits) != 1 ||
			saved.Bits[0] != 1 || s.progress() != fakeBlockSize {
			t.Fatalf("unexpected progress or checkpoint while block 1 hangs: %d, %+v, %v", s.progress(), saved, err)
		}
	})
}

func TestSchedulerHedgesWithoutCancelling(t *testing.T) {
	for _, availableAt := range []time.Duration{0, 45 * time.Second} {
		t.Run(availableAt.String(), func(t *testing.T) {
			schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
				s.providers = func(string) []protocol.DeviceID {
					if time.Since(s.started) >= availableAt {
						return []protocol.DeviceID{peerP, peerH}
					}
					return []protocol.DeviceID{peerP}
				}
				s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
					if req.peer == peerP {
						return silent(ctx)
					}
					return s.serveAfter(ctx, req, time.Millisecond)
				}
				s.start()
				want := max(availableAt, 30*time.Second)
				if err := s.finishBy(want + 250*time.Millisecond); err != nil {
					t.Fatal(err)
				}
				s.assertPublished("movie")
				reads := s.snapshot()
				if len(reads) != 2 || reads[0].peer != peerP || reads[1].peer != peerH ||
					reads[1].at < want || reads[1].cancelled || reads[0].returned {
					t.Fatalf("unexpected hedge timing or cancellation: %+v", reads)
				}
			})
		})
	}
}

func TestSchedulerRetriesCorruptBlockTwiceAtMost(t *testing.T) {
	for _, tc := range []struct {
		name      string
		permanent bool
		alternate bool
	}{
		{name: "transient"},
		{name: "permanent", permanent: true},
		{name: "alternate", alternate: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
				if tc.alternate {
					s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerP, peerH} }
				}
				s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
					if req.peer == peerP && (tc.permanent || req.number == 1) {
						return bytes.Repeat([]byte{255}, fakeBlockSize), nil
					}
					return s.serveAfter(ctx, req, time.Millisecond)
				}
				s.start()
				err := s.finishBy(time.Second)
				if tc.permanent {
					if !errors.Is(err, errBlockVerification) {
						t.Fatalf("corrupt source returned %v, want verification error", err)
					}
				} else {
					if err != nil {
						t.Fatal(err)
					}
					s.assertPublished("movie")
				}
				reads := s.snapshot()
				second := peerP
				if tc.alternate {
					second = peerH
				}
				if len(reads) != 2 || reads[0].peer != peerP || reads[1].peer != second {
					t.Fatalf("unexpected attempts for corrupt block: %+v", reads)
				}
			})
		})
	}
}

func TestSchedulerDoesNotRotateSlowBackupOut(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
		s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerP, peerH, peerB} }
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.peer != peerH {
				return silent(ctx)
			}
			return s.serveAfter(ctx, req, 12*time.Minute)
		}
		s.start()
		if err := s.finishBy(12*time.Minute + 30*time.Second); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
		reads := s.snapshot()
		if len(reads) != 3 || reads[1].peer != peerH || reads[1].at != 30*time.Second ||
			reads[1].end != 12*time.Minute+30*time.Second || reads[1].cancelled || reads[2].peer != peerB ||
			reads[2].at != time.Minute {
			t.Fatalf("unexpected backup progress: %+v", reads)
		}
	})
}

func TestSchedulerRetriesClosedRequestsAfterCooldown(t *testing.T) {
	for _, tc := range []struct {
		name        string
		withPrimary bool
		offline     bool
		failures    int
		deadline    time.Duration
	}{
		{"still listed", true, false, 1, 31 * time.Second},
		{"absent five seconds", true, true, 1, 36 * time.Second},
		{"only provider", false, false, 1, time.Second},
		{"repeated failures", false, false, 3, 2 * time.Second},
	} {
		t.Run(tc.name, func(t *testing.T) {
			schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
				s.providers = func(string) []protocol.DeviceID {
					if !tc.withPrimary {
						return []protocol.DeviceID{peerH}
					}
					elapsed := time.Since(s.started)
					if tc.offline && elapsed > 30*time.Second && elapsed < 35*time.Second {
						return []protocol.DeviceID{peerP}
					}
					return []protocol.DeviceID{peerP, peerH}
				}
				s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
					if req.peer == peerP {
						return silent(ctx)
					}
					if req.number <= tc.failures {
						return nil, protocol.ErrClosed
					}
					return s.serveAfter(ctx, req, time.Millisecond)
				}
				s.start()
				if err := s.finishBy(tc.deadline); err != nil {
					t.Fatal(err)
				}
				s.assertPublished("movie")
				var times []time.Duration
				for _, read := range s.snapshot() {
					if read.peer == peerH {
						times = append(times, read.at)
					}
				}
				if len(times) != tc.failures+1 {
					t.Fatalf("got %d requests to reconnecting peer after %d closed reads", len(times), tc.failures)
				}
				for i := 1; i < len(times); i++ {
					if times[i]-times[i-1] < 250*time.Millisecond {
						t.Fatalf("transport retry happened before cooldown: %v", times)
					}
				}
				if tc.offline && times[1] < 35*time.Second {
					t.Fatalf("requested while the peer was absent: %v", times)
				}
			})
		})
	}
}

func TestSchedulerSilentPeerDoesNotHoldOtherPeerCapacity(t *testing.T) {
	for _, n := range []int{8, 100} {
		t.Run(fmt.Sprint(n), func(t *testing.T) {
			schedulerFixture(t, offlineFiles(n, 4), func(s *schedulerTest) {
				s.providers = func(name string) []protocol.DeviceID {
					if name == "available" {
						return []protocol.DeviceID{peerH}
					}
					return []protocol.DeviceID{peerP}
				}
				s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
					if req.peer == peerP {
						return silent(ctx)
					}
					return s.serveAfter(ctx, req, time.Millisecond)
				}
				s.start()
				s.advance(time.Second)
				s.assertPublished("available")
				if s.peakParts > 16 || s.openParts() > 16 || s.peakRequests[peerP] != 8 {
					t.Fatalf("unexpected held capacity: live parts=%d, peak parts=%d, peak requests=%d",
						s.openParts(), s.peakParts, s.peakRequests[peerP])
				}
				s.cancel()
				if err := s.finishBy(250 * time.Millisecond); !errors.Is(err, context.Canceled) {
					t.Fatalf("cancel returned %v", err)
				}
				if fds := s.openParts(); fds != 0 {
					t.Fatalf("%d parts left open after cancel", fds)
				}
			})
		})
	}
}

func TestSchedulerBoundsPartsForManySmallFiles(t *testing.T) {
	schedulerFixture(t, offlineFiles(128, 1), func(s *schedulerTest) {
		s.start()
		if err := s.finishBy(time.Second); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("available")
		if s.peakParts > 12 || s.openParts() != 0 {
			t.Fatalf("one peer used %d open parts, %d still open; want peak <= 12", s.peakParts, s.openParts())
		}
	})
}

func TestSchedulerCapsOutstandingBytes(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", sizes: []int{protocol.MaxBlockSize, protocol.MaxBlockSize, protocol.MaxBlockSize}}}, func(s *schedulerTest) {
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			return s.serveAfter(ctx, req, time.Second)
		}
		s.start()
		s.advance(500 * time.Millisecond)
		if reads := s.snapshot(); len(reads) != 2 {
			t.Fatalf("got %d requests before any reply, want two 16 MiB blocks", len(reads))
		}
		if err := s.finishBy(3 * time.Second); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
	})
}

func TestSchedulerSilentPeerDoesNotCauseRequestStorm(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 100}}, func(s *schedulerTest) {
		s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerP, peerH} }
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.peer == peerP {
				return silent(ctx)
			}
			return s.serveAfter(ctx, req, time.Millisecond)
		}
		s.start()
		if err := s.finishBy(31 * time.Second); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
		reads := s.snapshot()
		silentReads := 0
		for _, read := range reads {
			if read.peer == peerP {
				silentReads++
			}
		}
		if silentReads == 0 || silentReads > 8 || len(reads)-100 > 8 {
			t.Fatalf("unexpected duplicate work: silent reads=%d, all reads=%d", silentReads, len(reads))
		}
	})
}

func TestSchedulerOneHungBlockLeavesPeerUsable(t *testing.T) {
	sizes := make([]int, 24)
	for i := range sizes {
		sizes[i] = fakeBlockSize
	}
	sizes[0] *= 2 // Equal outstanding bytes at block 3, so peer P wins the tie.
	schedulerFixture(t, []fakeFile{{name: "movie", sizes: sizes}}, func(s *schedulerTest) {
		s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerP, peerH} }
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.peer == peerP && req.block == 3 {
				return silent(ctx)
			}
			return s.serveAfter(ctx, req, 10*time.Millisecond)
		}
		s.start()
		if err := s.finishBy(31 * time.Second); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
		var hung, hedge, other bool
		for _, read := range s.snapshot() {
			if read.block == 3 && read.peer == peerP && !read.returned {
				hung = true
			}
			if read.block == 3 && read.peer == peerH && read.at >= 30*time.Second {
				hedge = true
			}
			if read.block > 16 && read.peer == peerP && read.at < 30*time.Second {
				other = true
			}
		}
		if !hung || !hedge || !other {
			t.Fatalf("one hung read prevented expected work: %+v", s.snapshot())
		}
	})
}

func TestSchedulerUsesTwoHealthyPeersWithoutDuplicates(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 64}}, func(s *schedulerTest) {
		s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerP, peerH} }
		s.start()
		if err := s.finishBy(time.Second); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
		var blocks [64]int
		readPeers := make(map[protocol.DeviceID]bool)
		for _, read := range s.snapshot() {
			blocks[read.block]++
			readPeers[read.peer] = true
		}
		for i, count := range blocks {
			if count != 1 {
				t.Fatalf("block %d requested %d times", i, count)
			}
		}
		if !readPeers[peerH] || !readPeers[peerP] {
			t.Fatalf("expected reads from both peers: %v", readPeers)
		}
	})
}

func TestSchedulerParksPartialFileWhilePeerIsAway(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 4}}, func(s *schedulerTest) {
		s.providers = func(string) []protocol.DeviceID {
			elapsed := time.Since(s.started)
			if elapsed >= 500*time.Millisecond && elapsed < 3*time.Second {
				return nil
			}
			return []protocol.DeviceID{peerP}
		}
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.block >= 2 && req.number == 1 {
				select {
				case <-time.After(500 * time.Millisecond):
					return nil, protocol.ErrClosed
				case <-ctx.Done():
					return nil, ctx.Err()
				}
			}
			return s.serveAfter(ctx, req, time.Millisecond)
		}
		s.start()
		s.advance(time.Second)
		if s.progress() != 2*fakeBlockSize || s.openParts() != 0 {
			t.Fatalf("part not parked with durable progress: bytes=%d, open parts=%d", s.progress(), s.openParts())
		}
		s.advance(time.Second)
		if s.progress() != 2*fakeBlockSize || s.openParts() != 0 {
			t.Fatalf("parked progress changed: bytes=%d, open parts=%d", s.progress(), s.openParts())
		}
		if err := s.finishBy(1250 * time.Millisecond); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
		if s.progress() != 4*fakeBlockSize {
			t.Fatalf("wrong completed progress: %d", s.progress())
		}
		for _, read := range s.snapshot() {
			if read.block < 2 && read.number != 1 {
				t.Fatalf("reopened file requested a durable block: %+v", read)
			}
		}
	})
}

func TestSchedulerDiskFullKeepsLastCheckpoint(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 2}}, func(s *schedulerTest) {
		full, err := os.OpenFile("/dev/full", os.O_WRONLY, 0)
		if err != nil {
			t.Fatal(err)
		}
		defer full.Close()
		s.writeAt = func(f *os.File, data []byte, offset int64) (int, error) {
			if offset == fakeBlockSize {
				return full.WriteAt(data, offset)
			}
			return f.WriteAt(data, offset)
		}
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			return s.serveAfter(ctx, req, time.Millisecond+time.Duration(req.block)*time.Second)
		}
		s.start()
		s.advance(100 * time.Millisecond)
		_, bitmap := stagingNames("media", "movie")
		path := filepath.Join(s.stage, bitmap)
		var before, after verifiedBlocks
		data, err := os.ReadFile(path)
		if err != nil || json.Unmarshal(data, &before) != nil || len(before.Bits) != 1 || before.Bits[0] != 1 {
			t.Fatalf("expected a durable first block: %v, %v", before.Bits, err)
		}
		if err := s.finishBy(2 * time.Second); !errors.Is(err, unix.ENOSPC) {
			t.Fatalf("expected disk full, got %v", err)
		}
		if p := s.job.progress; p.State != "failed" || p.Reason != "no-space" {
			t.Fatalf("disk full progress: %+v", p)
		}
		data, err = os.ReadFile(path)
		if err != nil || json.Unmarshal(data, &after) != nil || !bytes.Equal(before.Bits, after.Bits) ||
			before.Stamp != after.Stamp || s.progress() != fakeBlockSize {
			t.Fatalf("disk full changed the durable checkpoint or progress: %v, %v, %d", after.Bits, err, s.progress())
		}
	})
}

func TestSchedulerNamesStorageFailure(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
		s.writeAt = func(f *os.File, _ []byte, _ int64) (int, error) {
			return 0, &os.PathError{Op: "write", Path: f.Name(), Err: unix.EIO}
		}
		s.start()
		if err := s.finishBy(time.Second); !errors.Is(err, unix.EIO) {
			t.Fatalf("expected an I/O error, got %v", err)
		}
		if p := s.job.progress; p.State != "failed" || p.Reason != "storage-error" {
			t.Fatalf("storage failure progress: %+v", p)
		}
	})
}

func TestSchedulerWaitsForMissingIndexRow(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 2}}, func(s *schedulerTest) {
		away := func() bool {
			elapsed := time.Since(s.started)
			return elapsed >= 500*time.Millisecond && elapsed < 3*time.Second
		}
		s.lookup = func(name string) (protocol.FileInfo, bool) { return s.index[name], !away() }
		s.providers = func(string) []protocol.DeviceID {
			if away() {
				return nil
			}
			return []protocol.DeviceID{peerP}
		}
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.block == 1 && req.number == 1 {
				time.Sleep(500 * time.Millisecond)
				return nil, protocol.ErrClosed
			}
			return s.serveAfter(ctx, req, time.Millisecond)
		}
		s.start()
		s.advance(time.Second)
		select {
		case <-s.done:
			t.Fatalf("job stopped during index gap: %v", s.err)
		default:
		}
		if s.progress() != fakeBlockSize || s.openParts() != 0 {
			t.Fatalf("index gap lost the parked checkpoint: bytes=%d, parts=%d", s.progress(), s.openParts())
		}
		if err := s.finishBy(2250 * time.Millisecond); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
		if reads := s.snapshot(); len(reads) != 3 || reads[2].block != 1 || reads[2].at < 3*time.Second {
			t.Fatalf("unexpected requests across the index gap: %+v", reads)
		}
	})
}

func TestSchedulerRejectsConfirmedIndexChanges(t *testing.T) {
	for _, tc := range []struct {
		name   string
		change func(*protocol.FileInfo)
		want   string
	}{
		{"tombstone", func(fi *protocol.FileInfo) { fi.Deleted = true }, "was deleted during download"},
		{"size", func(fi *protocol.FileInfo) { fi.Size++ }, "changed during download"},
		{"hash", func(fi *protocol.FileInfo) { fi.BlocksHash = []byte{1} }, "changed during download"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
				s.lookup = func(name string) (protocol.FileInfo, bool) {
					fi := s.index[name]
					tc.change(&fi)
					return fi, true
				}
				s.start()
				if err := s.finishBy(peerRetryDelay); err == nil || !strings.Contains(err.Error(), tc.want) {
					t.Fatalf("changed index returned %v, want %q", err, tc.want)
				}
				if p := s.job.progress; p.State != "failed" || p.Reason != "index-changed" {
					t.Fatalf("changed index progress: %+v", p)
				}
			})
		})
	}
}

func TestSchedulerRefreshesPendingWhenQueueShrinks(t *testing.T) {
	files := []fakeFile{{name: "waiting", count: 1}}
	for i := range probeBudget {
		files = append(files, fakeFile{name: fmt.Sprintf("ready-%d", i), count: 1})
	}
	schedulerFixture(t, files, func(s *schedulerTest) {
		s.providers = func(name string) []protocol.DeviceID {
			if name == "waiting" && time.Since(s.started) < peerRetryDelay {
				return nil
			}
			return []protocol.DeviceID{peerP}
		}
		s.start()
		s.advance(100 * time.Millisecond)
		s.assertPublished(files[len(files)-1].name)
		if err := s.finishBy(151 * time.Millisecond); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("waiting")
		reads := s.snapshot()
		if last := reads[len(reads)-1]; len(reads) != len(files) || last.name != "waiting" || last.at != peerRetryDelay {
			t.Fatalf("pending file did not refresh on the next tick: %d reads, last %+v", len(reads), last)
		}
	})
}

func TestSchedulerClassifiesRepliesAcrossConnectionChanges(t *testing.T) {
	t.Run("reconnected after no connection", func(t *testing.T) {
		schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
			var connected atomic.Bool
			connected.Store(true)
			s.connected = connected.Load
			s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
				if req.number <= 2 {
					// The request found no connection, but by the time the
					// error reaches the scheduler IsConnectedTo is true.
					connected.Store(false)
					err := fmt.Errorf("requestGlobal: no connection to device: %s", req.peer.Short())
					connected.Store(true)
					return nil, err
				}
				return s.serveAfter(ctx, req, time.Millisecond)
			}
			s.start()
			if err := s.finishBy(time.Second); err != nil {
				t.Fatal(err)
			}
			s.assertPublished("movie")
			if reads := s.snapshot(); len(reads) != 3 || reads[2].at < 2*peerRetryDelay {
				t.Fatalf("transport failure consumed a content attempt or skipped cooldown: %+v", reads)
			}
		})
	})
	t.Run("disconnected after corrupt reply", func(t *testing.T) {
		schedulerFixture(t, []fakeFile{{name: "movie", count: 1}}, func(s *schedulerTest) {
			var connected atomic.Bool
			connected.Store(true)
			s.connected = connected.Load
			s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
				// The connection delivered a reply, then disappeared before
				// the scheduler could observe it. Availability is cached.
				connected.Store(false)
				return []byte("corrupt"), nil
			}
			s.start()
			if err := s.finishBy(time.Second); !errors.Is(err, errBlockVerification) {
				t.Fatalf("expected a terminal verification error, got %v", err)
			}
			if p := s.job.progress; p.State != "failed" || p.Reason != "peers-failed" {
				t.Fatalf("exhausted peers progress: %+v", p)
			}
			if reads := s.snapshot(); len(reads) != 2 {
				t.Fatalf("corrupt responses did not exhaust the peer: %+v", reads)
			}
		})
	})
}

func TestSchedulerKeepsCancelledReadsChargedAcrossJobs(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "first", count: peerRequests}, {name: "second", count: 3}}, func(s *schedulerTest) {
		first, second := s.files[:1], s.files[1:]
		reply := make(chan struct{})
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.name == "first" {
				select {
				case <-reply:
				case <-ctx.Done():
					return nil, ctx.Err()
				}
			}
			return s.serveAfter(ctx, req, time.Millisecond)
		}
		s.files = first
		s.start()
		s.advance(peerRetryDelay)
		s.cancel()
		if err := s.finishBy(peerRetryDelay); !errors.Is(err, context.Canceled) {
			t.Fatalf("first job did not stop promptly: %v", err)
		}
		if s.openParts() != 0 {
			t.Fatal("cancelled job still holds a part")
		}
		s.files = second
		s.job = downloadJob{session: s.job.session, progress: downloadProgress{Files: []fileProgress{{Name: "second"}}}}
		s.done = make(chan struct{})
		s.start()
		s.advance(time.Second)
		if reads := s.snapshot(); len(reads) != peerRequests {
			t.Fatalf("second job exceeded the live connection window: %+v", reads)
		}
		for _, read := range s.snapshot() {
			if read.returned {
				t.Fatalf("job cancellation interrupted an outstanding read: %+v", read)
			}
		}
		close(reply)
		if err := s.finishBy(2 * peerRetryDelay); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("second")
		if reads := s.snapshot(); len(reads) != peerRequests+3 || s.peakRequests[peerP] != peerRequests {
			t.Fatalf("unexpected session window: peak=%d, reads=%+v", s.peakRequests[peerP], reads)
		}
	})
}

// TestSchedulerUsesOnlyDevicesOfTheLocalOnlySession: in a local-only
// session a device paired after the start serves no block, also when it is
// the only provider.
func TestSchedulerUsesOnlyDevicesOfTheLocalOnlySession(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 16}, {name: "clip", count: 4}}, func(s *schedulerTest) {
		s.job.session.devices = map[protocol.DeviceID]bool{peerP: true}
		s.providers = func(name string) []protocol.DeviceID {
			if name == "clip" {
				return []protocol.DeviceID{peerH}
			}
			return []protocol.DeviceID{peerP, peerH}
		}
		s.start()
		s.advance(10 * time.Second)
		for _, read := range s.snapshot() {
			if read.peer != peerP {
				t.Fatalf("a device paired during the session served %+v", read)
			}
		}
		if got, want := s.progress(), int64(16*fakeBlockSize); got != want {
			t.Fatalf("progress %d, want only movie (%d)", got, want)
		}
	})
}

func (s *schedulerTest) setNearby(peers ...protocol.DeviceID) {
	nearby := make(map[protocol.DeviceID]bool)
	for _, peer := range peers {
		nearby[peer] = true
	}
	s.job.session.nearby.Store(&nearby)
}

// TestSchedulerReadsOnlyFromNearbyPeer: with a copy on a local peer the other
// one serves nothing, also while the local window is full and files wait. It
// serves the file only it has.
func TestSchedulerReadsOnlyFromNearbyPeer(t *testing.T) {
	files := []fakeFile{{name: "movie", count: 64}, {name: "far", count: 2}}
	for i := range 40 {
		files = append(files, fakeFile{name: fmt.Sprintf("photo-%d", i), count: 2})
	}
	schedulerFixture(t, files, func(s *schedulerTest) {
		s.setNearby(peerH)
		s.providers = func(name string) []protocol.DeviceID {
			if name == "far" {
				return []protocol.DeviceID{peerP}
			}
			return []protocol.DeviceID{peerP, peerH}
		}
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			return s.serveAfter(ctx, req, 100*time.Millisecond)
		}
		s.start()
		if err := s.finishBy(time.Minute); err != nil {
			t.Fatal(err)
		}
		for _, read := range s.snapshot() {
			if (read.peer == peerP) != (read.name == "far") {
				t.Fatalf("read from the wrong peer: %+v", read)
			}
		}
	})
}

// TestSchedulerMovesToPeerThatComesNearby: a download that began over the
// internet sends its next reads to a local peer once one connects.
func TestSchedulerMovesToPeerThatComesNearby(t *testing.T) {
	const arrival = time.Second
	schedulerFixture(t, []fakeFile{{name: "movie", count: 200}}, func(s *schedulerTest) {
		s.providers = func(string) []protocol.DeviceID {
			if time.Since(s.started) < arrival {
				return []protocol.DeviceID{peerP}
			}
			return []protocol.DeviceID{peerP, peerH}
		}
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			return s.serveAfter(ctx, req, 100*time.Millisecond)
		}
		s.start()
		s.advance(arrival - time.Millisecond)
		s.setNearby(peerH)
		if err := s.finishBy(time.Minute); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
		before, after := 0, 0
		for _, read := range s.snapshot() {
			switch {
			case read.peer == peerH:
				after++
			case read.at > arrival+peerRetryDelay:
				t.Fatalf("read over the internet after a local peer came: %+v", read)
			default:
				before++
			}
		}
		if before == 0 || after == 0 || before+after != 200 {
			t.Fatalf("unexpected split: %d before, %d after", before, after)
		}
	})
}

// TestSchedulerLeavesNearbyPeerThatFails: another peer takes over when the
// local one disconnects, serves bad content or goes silent with a full window.
func TestSchedulerLeavesNearbyPeerThatFails(t *testing.T) {
	for _, tc := range []struct {
		name   string
		reply  func(context.Context, *schedulerTest, fakeRequest) ([]byte, error)
		gone   bool
		within time.Duration
	}{
		{"disconnects", func(context.Context, *schedulerTest, fakeRequest) ([]byte, error) {
			return nil, protocol.ErrClosed
		}, true, 2 * time.Second},
		{"bad content", func(context.Context, *schedulerTest, fakeRequest) ([]byte, error) {
			return []byte("wrong"), nil
		}, false, 20 * time.Second},
		{"silent", func(ctx context.Context, _ *schedulerTest, _ fakeRequest) ([]byte, error) {
			return silent(ctx)
		}, false, 32 * time.Second},
	} {
		t.Run(tc.name, func(t *testing.T) {
			schedulerFixture(t, []fakeFile{{name: "movie", count: 64}, {name: "photo", count: 2}}, func(s *schedulerTest) {
				s.setNearby(peerH)
				s.providers = func(string) []protocol.DeviceID {
					if tc.gone && time.Since(s.started) >= 500*time.Millisecond {
						return []protocol.DeviceID{peerP}
					}
					return []protocol.DeviceID{peerH, peerP}
				}
				s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
					if req.peer == peerH {
						return tc.reply(ctx, s, req)
					}
					return s.serveAfter(ctx, req, time.Millisecond)
				}
				s.start()
				if err := s.finishBy(tc.within); err != nil {
					t.Fatal(err)
				}
				s.assertPublished("movie")
				s.assertPublished("photo")
			})
		})
	}
}

// TestSchedulerKeepsSlowNearbyPeerAlone: a local peer whose replies take longer
// than the hedge delay, but keep coming, still serves alone.
func TestSchedulerKeepsSlowNearbyPeerAlone(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 100}}, func(s *schedulerTest) {
		s.setNearby(peerH)
		s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerP, peerH} }
		var mu sync.Mutex
		var free time.Time
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.peer == peerP {
				return s.serveAfter(ctx, req, time.Millisecond)
			}
			// One link: a reply every 5 seconds, 40 seconds behind its request.
			mu.Lock()
			if now := time.Now(); free.Before(now) {
				free = now
			}
			free = free.Add(5 * time.Second)
			wait := time.Until(free)
			mu.Unlock()
			return s.serveAfter(ctx, req, wait)
		}
		s.start()
		if err := s.finishBy(10 * time.Minute); err != nil {
			t.Fatal(err)
		}
		for _, read := range s.snapshot() {
			if read.peer != peerH {
				t.Fatalf("read over the internet while the local peer delivers: %+v", read)
			}
		}
	})
}

// TestSchedulerLeavesNearbyPeerThatStaysListed: a local peer that stays a
// provider while its requests end in connection errors, at once or late, holds
// the download back only for the hedge delay.
func TestSchedulerLeavesNearbyPeerThatStaysListed(t *testing.T) {
	for _, delay := range []time.Duration{0, 20 * time.Second} {
		t.Run(delay.String(), func(t *testing.T) {
			schedulerFixture(t, []fakeFile{{name: "movie", count: 64}}, func(s *schedulerTest) {
				s.setNearby(peerH)
				s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerH, peerP} }
				s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
					if req.peer == peerP {
						return s.serveAfter(ctx, req, time.Millisecond)
					}
					select {
					case <-time.After(delay):
						return nil, protocol.ErrClosed
					case <-ctx.Done():
						return nil, ctx.Err()
					}
				}
				s.start()
				if err := s.finishBy(hedgeAfter + 2*delay + 5*time.Second); err != nil {
					t.Fatal(err)
				}
				s.assertPublished("movie")
			})
		})
	}
}

// TestSchedulerReplacesLostReplyOfNearbyPeer: a block whose reply never comes
// goes to another peer although the local one keeps delivering others.
func TestSchedulerReplacesLostReplyOfNearbyPeer(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 300}}, func(s *schedulerTest) {
		s.setNearby(peerH)
		s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerP, peerH} }
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.peer == peerH && req.block == 0 {
				return silent(ctx)
			}
			return s.serveAfter(ctx, req, 7*time.Second)
		}
		s.start()
		if err := s.finishBy(10 * time.Minute); err != nil {
			t.Fatal(err)
		}
		for _, read := range s.snapshot() {
			if read.peer == peerP && (read.block != 0 || read.at < lostAfter) {
				t.Fatalf("unexpected read over the internet: %+v", read)
			}
		}
	})
}

// TestSchedulerReturnsToNearbyPeerAfterRest: a local peer that dropped its
// link or lost a reply serves alone again in later jobs of the session.
func TestSchedulerReturnsToNearbyPeerAfterRest(t *testing.T) {
	for _, lost := range []bool{false, true} {
		t.Run(fmt.Sprintf("lost=%v", lost), func(t *testing.T) {
			files := []fakeFile{{name: "first", count: 32}, {name: "photo", count: 1}, {name: "movie", count: 100}}
			schedulerFixture(t, files, func(s *schedulerTest) {
				all := s.files
				s.setNearby(peerH)
				var dropped atomic.Bool
				s.providers = func(string) []protocol.DeviceID {
					if dropped.Load() {
						return []protocol.DeviceID{peerP}
					}
					return []protocol.DeviceID{peerP, peerH}
				}
				s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
					if req.name == "first" && req.peer == peerH {
						if lost && req.block == 24 {
							return silent(ctx)
						}
						if !lost && req.block >= 24 {
							dropped.Store(true)
							return nil, protocol.ErrClosed
						}
					}
					return s.serveAfter(ctx, req, 10*time.Millisecond)
				}
				for i, file := range all {
					s.files = all[i : i+1]
					s.job = downloadJob{session: s.job.session, progress: downloadProgress{Files: []fileProgress{{Name: file.Name}}}}
					s.done = make(chan struct{})
					before := len(s.snapshot())
					s.start()
					if err := s.finishBy(5 * time.Minute); err != nil {
						t.Fatal(err)
					}
					s.cancel()
					for _, read := range s.snapshot()[before:] {
						if i > 0 && read.peer != peerH {
							t.Fatalf("later job read over the internet: %+v", read)
						}
					}
					dropped.Store(false)
					time.Sleep(10 * time.Minute)
				}
			})
		})
	}
}

// TestSchedulerReturnsToNearbyPeerInFile: a local peer that was away for a
// minute serves alone again from its return, in the same file.
func TestSchedulerReturnsToNearbyPeerInFile(t *testing.T) {
	schedulerFixture(t, []fakeFile{{name: "movie", count: 400}}, func(s *schedulerTest) {
		const gone, back = 5 * time.Second, 65 * time.Second
		away := func() bool { d := time.Since(s.started); return d >= gone && d < back }
		s.setNearby(peerH)
		s.providers = func(string) []protocol.DeviceID {
			if away() {
				return []protocol.DeviceID{peerP}
			}
			return []protocol.DeviceID{peerP, peerH}
		}
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.peer == peerP {
				return s.serveAfter(ctx, req, 3*time.Second)
			}
			data, err := s.serveAfter(ctx, req, time.Second)
			if away() {
				return nil, protocol.ErrClosed
			}
			return data, err
		}
		s.start()
		if err := s.finishBy(10 * time.Minute); err != nil {
			t.Fatal(err)
		}
		for _, read := range s.snapshot() {
			if read.peer == peerP && read.at > back+peerRetryDelay {
				t.Fatalf("read over the internet after the local peer returned: %+v", read)
			}
		}
	})
}

// TestSchedulerLeavesSilentNearbyPeerWithLargeBlocks: two silent reads of the
// largest block fill the local window; it never counts as rested.
func TestSchedulerLeavesSilentNearbyPeerWithLargeBlocks(t *testing.T) {
	sizes := make([]int, 6)
	for i := range sizes {
		sizes[i] = protocol.MaxBlockSize
	}
	schedulerFixture(t, []fakeFile{{name: "movie", sizes: sizes}}, func(s *schedulerTest) {
		s.setNearby(peerH)
		s.providers = func(string) []protocol.DeviceID { return []protocol.DeviceID{peerH, peerP} }
		s.reply = func(ctx context.Context, req fakeRequest) ([]byte, error) {
			if req.peer == peerH {
				return silent(ctx)
			}
			return s.serveAfter(ctx, req, 25*time.Second)
		}
		s.start()
		// Six blocks, two at a time, after the hedge delay.
		if err := s.finishBy(hedgeAfter + 3*25*time.Second + 2*time.Second); err != nil {
			t.Fatal(err)
		}
		s.assertPublished("movie")
	})
}

func TestNearbyNeedsEveryLinkLocal(t *testing.T) {
	local, relay := deviceLink{IsLocal: true}, deviceLink{}
	for _, tc := range []struct {
		links deviceLinks
		want  bool
	}{
		{deviceLinks{Connected: true, Primary: local}, true},
		{deviceLinks{Connected: true, Primary: local, Secondary: []deviceLink{local}}, true},
		{deviceLinks{Connected: true, Primary: local, Secondary: []deviceLink{relay}}, false},
		{deviceLinks{Connected: true, Primary: relay, Secondary: []deviceLink{local}}, false},
		{deviceLinks{Primary: local}, false},
	} {
		if got := tc.links.nearby(); got != tc.want {
			t.Errorf("%+v: nearby %v, want %v", tc.links, got, tc.want)
		}
	}
}
