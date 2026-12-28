//go:build noassets

package bridge

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
)

const (
	peerRequests    = 8
	peerBytes       = 2 * protocol.MaxBlockSize
	hedgeAfter      = 30 * time.Second
	lostAfter       = 4 * hedgeAfter
	peerRetryDelay  = 250 * time.Millisecond
	maxPeerFailures = 2
	flushBatch      = 8
	probeBudget     = 64
	localOpens      = 4
)

type downloadStatus uint8

const (
	filePending downloadStatus = iota
	fileOpening
	fileActive
	filePublishing
	fileDone
)

type downloadBlockStatus uint8

const (
	blockNeeded downloadBlockStatus = iota
	blockReceived
	blockDurable
)

type peerWindow struct {
	mu        sync.Mutex
	requests  int
	bytes     int
	coolUntil time.Time
	// Requests without a reply, and since when the peer owes one: a request
	// starts the clock and only a delivery stops it, so errors do not.
	unanswered int
	owesSince  time.Time
	contactAt  time.Time // The last request or reply.
}

func (p *peerWindow) allows(size int, now time.Time) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.requests < peerRequests && p.bytes+size <= peerBytes && !now.Before(p.coolUntil)
}

// stalled reports a peer that was asked and delivered nothing for hedgeAfter.
func (p *peerWindow) stalled(now time.Time) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return !p.owesSince.IsZero() && now.Sub(p.owesSince) >= hedgeAfter && !p.rested(now)
}

// rested reports a peer nobody asked for a while: its old silence says nothing
// about it now. A peer that still holds reads rests longer, and only with room
// for another block, so that a preferred peer can always be asked.
func (p *peerWindow) rested(now time.Time) bool {
	quiet := now.Sub(p.contactAt)
	if p.unanswered == 0 {
		return quiet >= hedgeAfter
	}
	return quiet >= lostAfter && p.requests < peerRequests && p.bytes+protocol.MaxBlockSize <= peerBytes
}

func (p *peerWindow) asked(now time.Time) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.owesSince.IsZero() || p.rested(now) {
		p.owesSince = now
	}
	p.unanswered++
	p.contactAt = now
}

func (p *peerWindow) answered(delivered bool, now time.Time) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.unanswered--
	p.contactAt = now
	if !delivered {
		return
	}
	p.owesSince = time.Time{}
	if p.unanswered > 0 {
		p.owesSince = now
	}
}

func (p *peerWindow) outstandingBytes() int {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.bytes
}

func (p *peerWindow) add(requests, bytes int) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.requests += requests
	p.bytes += bytes
}

// Only one job may charge a session's windows at a time. Reads abandoned by
// earlier jobs can only release their own slots.
type downloadSession struct {
	ctx   context.Context
	reads sync.WaitGroup
	peers map[protocol.DeviceID]*peerWindow
	// devices, when set, are the only providers: those configured when a
	// local-only session started.
	devices map[protocol.DeviceID]bool
	// nearby holds the devices connected over a local network.
	nearby atomic.Pointer[map[protocol.DeviceID]bool]
}

func (s *downloadSession) isNearby(id protocol.DeviceID) bool {
	nearby := s.nearby.Load()
	return nearby != nil && (*nearby)[id]
}

func (s *downloadSession) peer(id protocol.DeviceID) *peerWindow {
	if s.peers == nil {
		s.peers = make(map[protocol.DeviceID]*peerWindow)
	}
	if s.peers[id] == nil {
		s.peers[id] = &peerWindow{}
	}
	return s.peers[id]
}

type blockRead struct {
	file, block int
	peer        protocol.DeviceID
	sentAt      time.Time
}

type receivedBlock struct {
	read *blockRead
	data []byte
}

type openReservation struct {
	peer            protocol.DeviceID
	requests, bytes int
}

type blockPeerFailure struct {
	count int
	err   error
}

type scheduledFile struct {
	info        protocol.FileInfo
	status      downloadStatus
	part        *partialFile
	blocks      []downloadBlockStatus
	reads       map[int][]*blockRead
	failures    map[int]map[protocol.DeviceID]blockPeerFailure
	received    []receivedBlock
	pending     int // Blocks not yet durable.
	flushing    bool
	local       bool
	triedLocal  bool
	counted     bool
	reservation openReservation
	providers   []protocol.DeviceID
	probeAt     time.Time
	probedAt    time.Time
}

type downloadEventKind uint8

const (
	opened downloadEventKind = iota
	replied
	flushed
	published
)

type downloadEvent struct {
	kind      downloadEventKind
	file      int
	part      *partialFile
	reply     receivedBlock
	batch     []receivedBlock
	written   int
	transport bool
	err       error
}

type downloadWriter func(*os.File, []byte, int64) (int, error)

// The scheduler owns all transfer state. Workers perform one request or one
// filesystem operation and hand their results back through events.
type downloadScheduler struct {
	job           *downloadJob
	ctx           context.Context
	cancel        context.CancelFunc
	in            blockSource
	folder        string
	root, stage   *os.Root
	writeAt       downloadWriter
	files         []scheduledFile
	pending       []int
	active        []int
	peers         map[protocol.DeviceID]*peerWindow
	events        chan downloadEvent
	workers       sync.WaitGroup
	probes, local int
	completed     int
	probeEpoch    time.Time
	openParts     int
}

func (j *downloadJob) downloadFiles(ctx context.Context, in blockSource, folder string, root *os.Root, files []protocol.FileInfo) error {
	return j.downloadWithWriter(ctx, in, folder, root, files, (*os.File).WriteAt)
}

func (j *downloadJob) downloadWithWriter(ctx context.Context, in blockSource, folder string, root *os.Root, files []protocol.FileInfo, writeAt downloadWriter) error {
	stage, err := openStaging(root)
	if err != nil {
		return err
	}
	defer stage.Close()

	ctx, cancel := context.WithCancel(ctx)
	s := downloadScheduler{
		job: j, ctx: ctx, cancel: cancel, in: in, folder: folder,
		root: root, stage: stage, writeAt: writeAt,
		files: make([]scheduledFile, len(files)), pending: make([]int, len(files)),
		peers: make(map[protocol.DeviceID]*peerWindow), events: make(chan downloadEvent),
		probes: probeBudget,
	}
	for i, info := range files {
		s.files[i].info = info
		s.pending[i] = i
	}
	return s.run()
}

func (s *downloadScheduler) run() error {
	defer s.shutdown()
	s.probeEpoch = time.Now()
	ticker := time.NewTicker(peerRetryDelay)
	defer ticker.Stop()
	tick := true
	for s.completed < len(s.files) {
		if err := s.ctx.Err(); err != nil {
			return err
		}
		now := time.Now()
		if err := s.scheduleOpenFiles(now); err != nil {
			return err
		}
		if tick || s.hasFreePeer(now) {
			if err := s.admit(now); err != nil {
				return err
			}
		}

		tick = false
		select {
		case <-s.ctx.Done():
			return s.ctx.Err()
		case event := <-s.events:
			if err := s.handle(event, time.Now()); err != nil {
				return fmt.Errorf("%s: %w", s.files[event.file].info.Name, err)
			}
		case <-ticker.C:
			s.probes = probeBudget
			tick = true
		}
	}
	return nil
}

func (s *downloadScheduler) shutdown() {
	s.cancel()
	done := make(chan struct{})
	go func() {
		s.workers.Wait()
		close(done)
	}()
	for {
		select {
		case event := <-s.events:
			s.finishEvent(event)
		case <-done:
			for i := range s.files {
				f := &s.files[i]
				s.releaseReservation(f)
				for _, reply := range f.received {
					s.release(reply.read)
				}
				if f.part != nil {
					f.part.file.Close()
				}
			}
			return
		}
	}
}

func (s *downloadScheduler) finishEvent(event downloadEvent) {
	// Finishing a local write can make progress durable during cancellation.
	switch event.kind {
	case opened:
		if event.part != nil {
			event.part.file.Close()
		}
	case flushed:
		for _, block := range event.batch {
			s.release(block.read)
		}
		s.checkpointProgress(event)
	case published:
		if event.err == nil {
			s.markComplete(event.file)
		}
	case replied:
		s.release(event.reply.read)
	}
}

func (s *downloadScheduler) start(event downloadEvent, work func(*downloadEvent)) {
	s.workers.Go(func() {
		func() {
			defer recoverTo(&event.err)
			work(&event)
		}()
		s.events <- event
	})
}

func (s *downloadScheduler) hasFreePeer(now time.Time) bool {
	for _, p := range s.peers {
		if p.allows(1, now) {
			return true
		}
	}
	return false
}

// Availability of durable copies is per file. Syncthing also returns
// block-specific temporary providers, which are excluded here.
func (s *downloadScheduler) probe(f *scheduledFile, now time.Time, interval time.Duration) error {
	if err := s.checkIndexedContent(f.info); err != nil {
		return err
	}
	available, err := s.in.BlockAvailability(s.folder, f.info, protocol.BlockInfo{})
	if err != nil {
		return err
	}
	f.providers = f.providers[:0]
	for _, a := range available {
		if s.job.session.devices != nil && !s.job.session.devices[a.ID] {
			continue
		}
		if !a.FromTemporary && !slices.Contains(f.providers, a.ID) {
			f.providers = append(f.providers, a.ID)
			if s.peers[a.ID] == nil {
				s.peers[a.ID] = s.job.session.peer(a.ID)
			}
		}
	}
	f.probedAt, f.probeAt = now, s.probeDeadline(now, interval)
	return nil
}

var errIndexChanged = errors.New("index changed")

func (s *downloadScheduler) checkIndexedContent(pinned protocol.FileInfo) error {
	current, ok, err := s.in.GlobalFileInfo(s.folder, pinned.Name)
	if err != nil {
		return err
	}
	if !ok || current.IsInvalid() {
		return nil
	}
	if current.IsDeleted() {
		return fmt.Errorf("%w: indexed file %q was deleted during download", errIndexChanged, pinned.Name)
	}
	if current.Type != pinned.Type || current.Size != pinned.Size || !bytes.Equal(current.BlocksHash, pinned.BlocksHash) {
		return fmt.Errorf("%w: indexed content for %q changed during download", errIndexChanged, pinned.Name)
	}
	return nil
}

// Expire provider caches on scheduler ticks. An off-tick event can refresh
// early, but a cache deadline never falls just after its next eligible tick.
func (s *downloadScheduler) probeDeadline(at time.Time, interval time.Duration) time.Time {
	if at.IsZero() {
		return at
	}
	return s.probeEpoch.Add(at.Sub(s.probeEpoch).Truncate(peerRetryDelay) + interval)
}

func (s *downloadScheduler) admit(now time.Time) error {
	interval := peerRetryDelay * time.Duration(max(1, (len(s.pending)+probeBudget-1)/probeBudget))
	next := s.pending[:0]
	for _, index := range s.pending {
		f := &s.files[index]
		if deadline := s.probeDeadline(f.probedAt, interval); deadline.Before(f.probeAt) {
			f.probeAt = deadline
		}
		if !f.triedLocal && s.local < localOpens && s.canOpen() {
			f.triedLocal = true
			if s.mayHaveLocalCopy(f) {
				f.local = true
				s.local++
				s.open(index)
				continue
			}
		}
		probed := false
		if !now.Before(f.probeAt) && s.probes > 0 {
			if err := s.probe(f, now, interval); err != nil {
				return err
			}
			probed = true
		}
		if now.Before(f.probeAt) && s.canOpen() && s.reserve(f, now) {
			s.open(index)
			continue
		}
		if probed {
			s.probes--
			if err := exhausted(f); err != nil {
				return fmt.Errorf("%s: %w", f.info.Name, err)
			}
		}
		next = append(next, index)
	}
	s.pending = next
	return nil
}

func (s *downloadScheduler) mayHaveLocalCopy(f *scheduledFile) bool {
	if f.info.Size == 0 {
		return true
	}
	part, _ := stagingNames(s.folder, f.info.Name)
	_, partErr := s.stage.Lstat(part)
	_, dstErr := s.root.Lstat(filepath.FromSlash(f.info.Name))
	return !errors.Is(partErr, fs.ErrNotExist) || !errors.Is(dstErr, fs.ErrNotExist)
}

// preferred reports a provider on a local network that delivers. While a file
// has one, other providers serve only the blocks it cannot.
func (s *downloadScheduler) preferred(id protocol.DeviceID, now time.Time) bool {
	return s.job.session.isNearby(id) && !s.peers[id].stalled(now)
}

// mayServe reports whether peer may read block i: it is eligible, and either
// preferred itself or no preferred provider can read the block or is reading
// it. A read older than lostAfter no longer counts, since its reply may be lost.
func (s *downloadScheduler) mayServe(f *scheduledFile, peer protocol.DeviceID, i int, now time.Time) bool {
	if !f.eligible(peer, i) {
		return false
	}
	if s.preferred(peer, now) {
		return true
	}
	for _, read := range f.reads[i] {
		if now.Sub(read.sentAt) < lostAfter && s.preferred(read.peer, now) {
			return false
		}
	}
	return !slices.ContainsFunc(f.providers, func(id protocol.DeviceID) bool {
		return s.preferred(id, now) && f.eligible(id, i)
	})
}

func (s *downloadScheduler) hasFreeProvider(f *scheduledFile, now time.Time) bool {
	// Without reads or failures mayServe gives every block to a preferred provider,
	// so a full one ends the search before it walks the blocks.
	onlyPreferred := len(f.reads) == 0 && len(f.failures) == 0 &&
		slices.ContainsFunc(f.providers, func(id protocol.DeviceID) bool { return s.preferred(id, now) })
	for _, id := range f.providers {
		if s.peers[id].allows(1, now) && (!onlyPreferred || s.preferred(id, now)) {
			return true
		}
	}
	return false
}

func (s *downloadScheduler) reserve(f *scheduledFile, now time.Time) bool {
	if !s.hasFreeProvider(f, now) {
		return false
	}
	for i, block := range f.info.Blocks {
		if block.Size == 0 || !f.wanted(i, now, false) {
			continue
		}
		peer, p := s.bestPeer(f, i, now)
		if p == nil {
			continue
		}
		r := openReservation{peer: peer}
		for k, b := range f.info.Blocks[i:] {
			index := i + k
			if b.Size == 0 || !f.wanted(index, now, false) || !s.mayServe(f, peer, index, now) {
				continue
			}
			if !p.allows(b.Size, now) {
				break
			}
			p.add(1, b.Size)
			r.requests++
			r.bytes += b.Size
		}
		f.reservation = r
		return true
	}
	return false
}

func (s *downloadScheduler) canOpen() bool {
	// Publishing and local recovery can hold a part after its peer slots
	// are returned. Count those descriptors toward the job's open limit.
	return s.openParts < len(s.peers)*peerRequests+localOpens
}

func (s *downloadScheduler) open(index int) {
	f := &s.files[index]
	f.status, f.triedLocal = fileOpening, true
	s.openParts++
	info, folder := f.info, s.folder
	s.start(downloadEvent{kind: opened, file: index}, func(event *downloadEvent) {
		event.err = mkdirParents(s.root, filepath.Dir(filepath.FromSlash(info.Name)), syncDirectory)
		if event.err != nil {
			return
		}
		published, err := alreadyPublished(s.ctx, s.root, s.stage, folder, info, syncDirectory)
		event.err = err
		if err == nil {
			if published {
				event.err = s.checkIndexedContent(info)
			} else {
				event.part, event.err = openPartial(s.ctx, s.stage, folder, info)
			}
		}
	})
}

func (s *downloadScheduler) scheduleOpenFiles(now time.Time) error {
	next := s.active[:0]
	parked := false
	for _, index := range s.active {
		f := &s.files[index]
		if f.status == fileDone {
			continue
		}
		if f.status == fileActive {
			if f.pending == 0 && !f.flushing {
				s.publish(index)
			} else {
				if !now.Before(f.probeAt) {
					if err := s.probe(f, now, peerRetryDelay); err != nil {
						return err
					}
				}
				s.assign(index, now)
				s.flush(index)
				if err := exhausted(f); err != nil {
					// Confirm that the provider set did not change since
					// the last probe before reporting a terminal failure.
					if err := s.probe(f, now, peerRetryDelay); err != nil {
						return err
					}
					if err := exhausted(f); err != nil {
						return fmt.Errorf("%s: %w", f.info.Name, err)
					}
					s.assign(index, now)
				}
				if !f.flushing && !f.hasNeededRead() {
					if err := f.part.file.Close(); err != nil {
						return err
					}
					f.part, f.status = nil, filePending
					s.openParts--
					s.releaseLocal(f)
					s.pending = append(s.pending, index)
					parked = true
					continue
				}
			}
		}
		next = append(next, index)
	}
	s.active = next
	if parked {
		slices.Sort(s.pending)
	}
	return nil
}

func (f *scheduledFile) wanted(i int, now time.Time, hedge bool) bool {
	if len(f.blocks) > 0 && f.blocks[i] != blockNeeded {
		return false
	}
	reads := f.reads[i]
	if !hedge {
		return len(reads) == 0
	}
	if len(reads) == 0 {
		return false
	}
	for _, req := range reads {
		if now.Sub(req.sentAt) < hedgeAfter {
			return false
		}
	}
	return true
}

func (f *scheduledFile) hasNeededRead() bool {
	for i, reads := range f.reads {
		if f.blocks[i] == blockNeeded && len(reads) > 0 {
			return true
		}
	}
	return false
}

func (f *scheduledFile) eligible(peer protocol.DeviceID, i int) bool {
	if f.failures[i][peer].count >= maxPeerFailures {
		return false
	}
	for _, read := range f.reads[i] {
		if read.peer == peer {
			return false
		}
	}
	return true
}

func (s *downloadScheduler) bestPeer(f *scheduledFile, i int, now time.Time) (protocol.DeviceID, *peerWindow) {
	var peer protocol.DeviceID
	var best *peerWindow
	var bestBytes int
	for _, id := range f.providers {
		p := s.peers[id]
		if p.allows(f.info.Blocks[i].Size, now) && s.mayServe(f, id, i, now) {
			if bytes := p.outstandingBytes(); best == nil || bytes < bestBytes {
				peer, best, bestBytes = id, p, bytes
			}
		}
	}
	return peer, best
}

func (s *downloadScheduler) assign(index int, now time.Time) {
	f := &s.files[index]
	if !s.hasFreeProvider(f, now) {
		return
	}
	for _, hedge := range []bool{false, true} {
		for i := range f.blocks {
			if !f.wanted(i, now, hedge) {
				continue
			}
			if peer, p := s.bestPeer(f, i, now); p != nil {
				s.request(index, i, peer, now)
			}
		}
	}
}

func (s *downloadScheduler) request(index, i int, peer protocol.DeviceID, now time.Time) {
	f := &s.files[index]
	name, block := f.info.Name, f.info.Blocks[i]
	req := &blockRead{file: index, block: i, peer: peer, sentAt: now}
	f.reads[i] = append(f.reads[i], req)
	p := s.peers[peer]
	p.asked(now)
	p.add(1, block.Size)
	s.releaseLocal(f)
	// BEP has no cancellation message. Read on the session context so an
	// abandoned request stays charged until the reply or connection closes.
	session := s.job.session
	jobDone, events, in, folder := s.ctx.Done(), s.events, s.in, s.folder
	session.reads.Go(func() {
		event := downloadEvent{kind: replied, file: index, reply: receivedBlock{read: req}}
		event.reply.data, event.transport, event.err = readVerifiedBlock(session.ctx, in, peer, folder, name, i, block)
		p.answered(event.err == nil, time.Now())
		select {
		case events <- event:
		case <-jobDone:
			p.add(-1, -block.Size)
		}
	})
}

func (s *downloadScheduler) release(req *blockRead) {
	p := s.peers[req.peer]
	p.add(-1, -s.files[req.file].info.Blocks[req.block].Size)
}

func (s *downloadScheduler) releaseLocal(f *scheduledFile) {
	if f.local {
		f.local = false
		s.local--
	}
}

var errPeersFailed = errors.New("all providers failed")

func exhausted(f *scheduledFile) error {
	if len(f.providers) == 0 {
		return nil
	}
	for i, peerFailures := range f.failures {
		if (len(f.blocks) > 0 && f.blocks[i] != blockNeeded) || len(f.reads[i]) > 0 {
			continue
		}
		var failures []error
		for _, peer := range f.providers {
			if failure := peerFailures[peer]; failure.count >= maxPeerFailures {
				failures = append(failures, failure.err)
			}
		}
		if len(failures) == len(f.providers) {
			return fmt.Errorf("%w for block %d: %w", errPeersFailed, i, errors.Join(failures...))
		}
	}
	return nil
}

func (s *downloadScheduler) handle(event downloadEvent, now time.Time) error {
	f := &s.files[event.file]
	switch event.kind {
	case opened:
		if event.err != nil {
			return event.err
		}
		return s.recordOpened(event, now)
	case replied:
		s.recordReply(event, now)
	case flushed:
		f.flushing = false
		for _, block := range event.batch {
			s.release(block.read)
		}
		s.checkpointProgress(event)
	case published:
		if event.err == nil {
			f.part = nil // publish closed the file.
			s.markComplete(event.file)
		}
	}
	if event.kind == replied {
		return nil
	}
	return event.err
}

func (s *downloadScheduler) recordOpened(event downloadEvent, now time.Time) error {
	f := &s.files[event.file]
	r := s.releaseReservation(f)
	if event.part == nil {
		if !f.counted {
			for _, block := range f.info.Blocks {
				s.job.advance(event.file, int64(block.Size), true)
			}
		}
		s.markComplete(event.file)
		return nil
	}

	f.status, f.part = fileActive, event.part
	if f.blocks == nil {
		f.blocks = make([]downloadBlockStatus, len(f.info.Blocks))
		f.reads = make(map[int][]*blockRead)
	}
	f.pending = 0
	for i, block := range f.info.Blocks {
		if f.part.verified(i) || block.Size == 0 {
			f.blocks[i] = blockDurable
			if !f.counted {
				s.job.advance(event.file, int64(block.Size), true)
			}
		} else {
			f.blocks[i] = blockNeeded
			f.pending++
		}
	}
	f.counted = true
	s.active = append(s.active, event.file)
	slices.Sort(s.active)

	f.probeAt = s.probeDeadline(f.probedAt, peerRetryDelay)
	if r.requests != 0 && f.pending > 0 && !now.Before(f.probeAt) {
		if err := s.probe(f, now, peerRetryDelay); err != nil {
			return err
		}
	}
	if r.requests != 0 && slices.Contains(f.providers, r.peer) {
		// Transfer the reservation to the first requests before another
		// file can take the released slots. Resume may need fewer blocks.
		p := s.peers[r.peer]
		for i, block := range f.info.Blocks {
			if r.requests == 0 {
				break
			}
			if !f.wanted(i, now, false) || !s.mayServe(f, r.peer, i, now) ||
				block.Size > r.bytes || !p.allows(block.Size, now) {
				continue
			}
			s.request(event.file, i, r.peer, now)
			r.requests--
			r.bytes -= block.Size
		}
	}
	return nil
}

func (s *downloadScheduler) releaseReservation(f *scheduledFile) openReservation {
	r := f.reservation
	if r.requests != 0 {
		s.peers[r.peer].add(-r.requests, -r.bytes)
		f.reservation = openReservation{}
	}
	return r
}

func (s *downloadScheduler) recordReply(event downloadEvent, now time.Time) {
	reply := event.reply
	req := reply.read
	f := &s.files[req.file]
	f.reads[req.block] = slices.DeleteFunc(f.reads[req.block], func(r *blockRead) bool { return r == req })
	if event.err != nil {
		p := s.peers[req.peer]
		p.mu.Lock()
		p.coolUntil = now.Add(peerRetryDelay)
		p.mu.Unlock()
	}
	if f.blocks[req.block] == blockNeeded {
		if event.err == nil {
			f.blocks[req.block] = blockReceived
			f.received = append(f.received, reply)
			return // Keep the slot charged until the checkpoint finishes.
		}
		if !event.transport {
			if f.failures == nil {
				f.failures = make(map[int]map[protocol.DeviceID]blockPeerFailure)
			}
			if f.failures[req.block] == nil {
				f.failures[req.block] = make(map[protocol.DeviceID]blockPeerFailure)
			}
			failed := f.failures[req.block][req.peer]
			failed.count++
			failed.err = fmt.Errorf("%s: %w", req.peer.Short(), event.err)
			f.failures[req.block][req.peer] = failed
		}
	}
	s.release(req)
}

func (s *downloadScheduler) flush(index int) {
	f := &s.files[index]
	if f.flushing || len(f.received) == 0 {
		return
	}
	f.flushing = true
	batch := append([]receivedBlock(nil), f.received[:min(flushBatch, len(f.received))]...)
	f.received = slices.Delete(f.received, 0, len(batch))
	part, blocks := f.part, f.info.Blocks
	s.start(downloadEvent{kind: flushed, file: index, batch: batch}, func(event *downloadEvent) {
		indices := make([]int, len(batch))
		for i, b := range batch {
			indices[i] = b.read.block
		}
		if err := part.beginBatch(indices); err != nil {
			event.err = err
			return
		}
		written := 0
		for _, b := range batch {
			i := b.read.block
			if _, err := s.writeAt(part.file, b.data, blocks[i].Offset); err != nil {
				event.err = err
				break
			}
			part.mark(i)
			written++
		}
		if written > 0 {
			if err := part.checkpoint(); err != nil {
				event.err = errors.Join(event.err, err)
				return
			}
			event.written = written
		}
	})
}

func (s *downloadScheduler) checkpointProgress(event downloadEvent) {
	f := &s.files[event.file]
	for _, b := range event.batch[:event.written] {
		i := b.read.block
		f.blocks[i] = blockDurable
		f.pending--
		delete(f.failures, i)
		s.job.advance(event.file, int64(f.info.Blocks[i].Size), false)
	}
}

func (s *downloadScheduler) publish(index int) {
	f := &s.files[index]
	f.status = filePublishing
	part, info := f.part, f.info
	s.start(downloadEvent{kind: published, file: index}, func(event *downloadEvent) {
		s.job.mu.Lock()
		defer s.job.mu.Unlock()
		if err := s.ctx.Err(); err != nil {
			event.err = err
			return
		}
		if err := s.checkIndexedContent(info); err != nil {
			event.err = err
			return
		}
		event.err = part.publish(s.root, filepath.FromSlash(info.Name), info.Size, info.ModTime())
	})
}

func (s *downloadScheduler) markComplete(index int) {
	f := &s.files[index]
	f.status = fileDone
	s.openParts--
	s.releaseLocal(f)
	s.completed++
	s.job.mu.Lock()
	s.job.progress.Files[index].Completed = true
	s.job.mu.Unlock()
}
