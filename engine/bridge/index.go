//go:build noassets

package bridge

import (
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
)

// GlobalTree returns entries under prefix as a JSON array.
// Use an empty prefix for the root and a depth of -1 for all descendants.
func GlobalTree(folder, prefix string, depth int) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return "", errStopped
	}
	tree, err := instance.app.Internals.GlobalTree(folder, prefix, depth, false)
	if err != nil {
		return "", err
	}
	return asJSON(tree)
}

// GlobalFiles returns one index entry per requested name, in input order.
// Each lookup reflects the index the phone holds at the time of that lookup.
func GlobalFiles(folder, namesJSON string) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return "", errStopped
	}
	var names []string
	if err := json.Unmarshal([]byte(namesJSON), &names); err != nil {
		return "", fmt.Errorf("global file names: %w", err)
	}
	if names == nil {
		return "", errors.New("global file names must be an array")
	}
	type entry struct {
		Name  string `json:"name"`
		State string `json:"state"`
		Size  int64  `json:"size"`
		fileIdentity
	}
	entries := make([]entry, 0, len(names))
	for _, name := range names {
		fi, ok, err := instance.app.Internals.GlobalFileInfo(folder, name)
		if err != nil {
			return "", err
		}
		item := entry{Name: name, State: globalFileState(fi, ok)}
		if ok {
			item.Size = fi.Size
			item.fileIdentity = indexedIdentity(fi)
		}
		entries = append(entries, item)
	}
	return asJSON(entries)
}

type fileIdentity struct {
	BlocksHash string    `json:"blocksHash"`
	ModTime    time.Time `json:"modTime"`
	Version    string    `json:"version"`
}

func indexedIdentity(fi protocol.FileInfo) fileIdentity {
	return fileIdentity{hex.EncodeToString(fi.BlocksHash), fi.ModTime().UTC(), fi.Version.String()}
}

// FileInfo returns the global regular file's metadata as JSON.
func FileInfo(folder, name string) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return "", errStopped
	}
	fi, err := indexedFile(instance.app.Internals, folder, name)
	if err != nil {
		return "", err
	}
	return asJSON(struct {
		Size       int64     `json:"size"`
		ModTime    time.Time `json:"modTime"`
		BlocksHash string    `json:"blocksHash"`
		BlockCount int       `json:"blockCount"`
	}{fi.Size, fi.ModTime().UTC(), hex.EncodeToString(fi.BlocksHash), len(fi.Blocks)})
}

var errStopped = errors.New("syncthing is stopped")

type fileIndex interface {
	GlobalFileInfo(folder, name string) (protocol.FileInfo, bool, error)
}

func indexedFile(in fileIndex, folder, name string) (protocol.FileInfo, error) {
	fi, ok, err := in.GlobalFileInfo(folder, name)
	if err != nil {
		return fi, err
	}
	if globalFileState(fi, ok) != "file" {
		return fi, fmt.Errorf("%q is not an indexed regular file in folder %q", name, folder)
	}
	return fi, nil
}

func globalFileState(fi protocol.FileInfo, ok bool) string {
	switch {
	case !ok:
		return "absent"
	case fi.IsInvalid():
		return "other"
	case fi.IsDeleted():
		return "deleted"
	case fi.Type == protocol.FileInfoTypeFile:
		return "file"
	default:
		return "other"
	}
}

func asJSON(value any) (string, error) {
	data, err := json.Marshal(value)
	return string(data), err
}
