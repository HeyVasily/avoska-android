//go:build noassets

package bridge

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"iter"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
)

// listPageBytes is about how large a page of a list gets.
const listPageBytes = 128 << 10

// indexedRow is what a list needs of one global entry.
type indexedRow struct {
	name     string
	sequence int64
	modTime  time.Time
	size     int64
	kind     protocol.FileInfoType
	deleted  bool
	invalid  bool
}

type listEntry struct {
	name      string
	modMillis int64
	size      int64
	directory bool
	// other is what the app does not list, such as a symlink.
	other bool
}

// IndexList is the list of one folder's files and directories. ReadIndex reads
// it whole in one query, so every page shows the same state of the index,
// whatever Syncthing stores meanwhile. It is one reader's.
type IndexList struct {
	owner     *running
	revision  string
	unchanged bool
	entries   []listEntry
	count     int
	next      int
}

// ReadIndex reads the list of a folder. known is the revision of the list the
// caller has, or "": when it is still current the result is Unchanged and has
// no pages. The bridge's lock is not held during the read; Stop ends it.
func ReadIndex(folder, known string) (list *IndexList, err error) {
	defer recoverTo(&err)
	mu.Lock()
	r := instance
	if r == nil {
		mu.Unlock()
		return nil, errStopped
	}
	if _, shared := r.cfg.Folder(folder); !shared {
		mu.Unlock()
		return nil, fmt.Errorf("unknown folder %q", folder)
	}
	r.reads.Add(1)
	mu.Unlock()
	defer r.reads.Done()

	all, failed := r.app.Internals.AllGlobalFiles(folder)
	rows := func(yield func(indexedRow) bool) {
		for f := range all {
			if !yield(indexedRow{filepath.ToSlash(f.Name), f.Sequence, f.ModTime(), f.Size, f.Type, f.Deleted, f.IsInvalid()}) {
				return
			}
		}
	}
	revision, entries, err := listRows(r.reading, rows)
	if err := errors.Join(err, failed()); err != nil {
		return nil, err
	}
	list = &IndexList{owner: r, revision: revision}
	if revision == known {
		list.unchanged = true
	} else {
		list.entries, list.count = entries, len(entries)
	}
	return list, nil
}

// listRows makes the list and its revision from the global rows in the order
// of their names. Syncthing gives each row it stores a new sequence and then
// changes only its flags, so a different list has a different revision, also
// when an event about it was lost or a computer sent its whole index again.
// Of the flags only the invalid ones count: Syncthing clears "needed" on one
// ignored file after the other for a long time after an exchange.
func listRows(ctx context.Context, rows iter.Seq[indexedRow]) (string, []listEntry, error) {
	digest := sha256.New()
	var entries []listEntry
	// Directories that are not in the index though their files are: Syncthing
	// never announces one with a temporary name.
	missing := make(map[string]bool)
	lastDir := "."
	// inDirectory reports whether every parent of name is a directory, and adds the missing ones.
	var inDirectory func(dir string) bool
	inDirectory = func(dir string) bool {
		if dir == lastDir || dir == "." || missing[dir] {
			return true
		}
		if path.IsAbs(dir) {
			return false // it has no parent in the folder, and "/" is its own
		}
		if i, found := slices.BinarySearchFunc(entries, dir, func(e listEntry, name string) int { return strings.Compare(e.name, name) }); found {
			return entries[i].directory
		}
		if !inDirectory(path.Dir(dir)) {
			return false
		}
		missing[dir] = true
		return true
	}
	for row := range rows {
		if err := ctx.Err(); err != nil {
			return "", nil, errStopped
		}
		var key [11]byte
		binary.LittleEndian.PutUint64(key[:], uint64(row.sequence))
		key[8] = byte(row.kind)
		if row.deleted {
			key[9] = 1
		}
		if row.invalid {
			key[10] = 1
		}
		digest.Write(key[:])
		if row.deleted || row.invalid {
			continue
		}
		if len(entries) > 0 && row.name <= entries[len(entries)-1].name {
			return "", nil, errors.New("the index is not in the order of its names")
		}
		dir := path.Dir(row.name)
		if !inDirectory(dir) {
			continue // under a name that is a file or a symlink now
		}
		lastDir = dir
		e := listEntry{name: row.name, modMillis: row.modTime.UnixMilli(), size: row.size}
		e.directory = row.kind == protocol.FileInfoTypeDirectory
		e.other = !e.directory && row.kind != protocol.FileInfoTypeFile
		entries = append(entries, e)
	}
	entries = slices.DeleteFunc(entries, func(e listEntry) bool { return e.other })
	for name := range missing {
		entries = append(entries, listEntry{name: name, directory: true})
	}
	if len(missing) > 0 {
		slices.SortFunc(entries, func(a, b listEntry) int { return strings.Compare(a.name, b.name) })
	}
	return hex.EncodeToString(digest.Sum(nil)), entries, nil
}

// Revision names the state of the index this list shows.
func (l *IndexList) Revision() string { return l.revision }

// Unchanged reports that the index is as the caller knows it; there are no pages.
func (l *IndexList) Unchanged() bool { return l.unchanged }

// Count is the number of entries in all pages.
func (l *IndexList) Count() int { return l.count }

// Next returns the next page, or an empty one after the last. It fails once
// the Syncthing the list came from has stopped.
//
// A page is a sequence of entries, each: a byte (1 for a directory), the
// number of bytes its path shares with the previous path, the number of bytes
// that follow it, those bytes in UTF-8, the size and the modification time in
// Unix milliseconds. Numbers are unsigned varints, the time a zigzag one. The
// first path of a page shares nothing.
func (l *IndexList) Next() (page []byte, err error) {
	defer recoverTo(&err)
	mu.Lock()
	current := instance == l.owner
	mu.Unlock()
	if !current {
		return nil, errStopped
	}
	var out bytes.Buffer
	var number [binary.MaxVarintLen64]byte
	previous := ""
	for l.next < len(l.entries) && out.Len() < listPageBytes {
		e := &l.entries[l.next]
		shared := 0
		for shared < len(previous) && shared < len(e.name) && previous[shared] == e.name[shared] {
			shared++
		}
		if e.directory {
			out.WriteByte(1)
		} else {
			out.WriteByte(0)
		}
		out.Write(number[:binary.PutUvarint(number[:], uint64(shared))])
		out.Write(number[:binary.PutUvarint(number[:], uint64(len(e.name)-shared))])
		out.WriteString(e.name[shared:])
		out.Write(number[:binary.PutUvarint(number[:], uint64(e.size))])
		out.Write(number[:binary.PutVarint(number[:], e.modMillis)])
		previous = e.name
		l.next++
	}
	if l.next == len(l.entries) {
		l.entries, l.next = nil, 0 // the reader has it all
	}
	return out.Bytes(), nil
}
