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

// GlobalTree returns the immediate entries under prefix as a JSON array.
// Use an empty prefix for the root of the folder.
func GlobalTree(folder, prefix string) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return "", errStopped
	}
	tree, err := instance.app.Internals.GlobalTree(folder, prefix, 0, false)
	if err != nil {
		return "", err
	}
	return asJSON(tree)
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
	if !ok || fi.IsDeleted() || fi.IsInvalid() || fi.Type != protocol.FileInfoTypeFile {
		return fi, fmt.Errorf("%q is not an indexed regular file in folder %q", name, folder)
	}
	return fi, nil
}

func asJSON(value any) (string, error) {
	data, err := json.Marshal(value)
	return string(data), err
}
