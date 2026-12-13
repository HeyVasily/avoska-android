//go:build noassets

package bridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"sync"
	"time"

	"github.com/syncthing/syncthing/lib/events"
	"github.com/syncthing/syncthing/lib/protocol"
)

// linksMaxAge bounds how long a reading is used. Syncthing reports a new
// connection as an event, but not the close of a replaced worse one.
const linksMaxAge = time.Second

// localLinks knows which connected devices Syncthing reaches only through
// links it marks local (isLocal in /rest/system/connections). A new
// connection makes the next check read again.
type localLinks struct {
	read func() (map[protocol.DeviceID]bool, error)

	mu     sync.Mutex
	local  map[protocol.DeviceID]bool
	readAt time.Time
	// gen changes with every connection event; a reading taken across one
	// is used once and then read again.
	gen, readGen uint64
}

func (l *localLinks) isLocal(id protocol.DeviceID) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.local == nil || l.readGen != l.gen || time.Since(l.readAt) >= linksMaxAge {
		gen := l.gen
		l.mu.Unlock()
		local, err := l.read()
		l.mu.Lock()
		if err != nil {
			// No device qualifies until the next reading.
			local = map[protocol.DeviceID]bool{}
		}
		l.local, l.readAt, l.readGen = local, time.Now(), gen
	}
	return l.local[id]
}

func (l *localLinks) invalidate() {
	l.mu.Lock()
	l.gen++
	l.mu.Unlock()
}

// watch invalidates the reading on every connection change until ctx ends.
func (l *localLinks) watch(ctx context.Context, evLogger events.Logger) {
	sub := evLogger.Subscribe(events.DeviceConnected | events.DeviceDisconnected)
	go func() {
		defer sub.Unsubscribe()
		for {
			select {
			case <-ctx.Done():
				return
			case <-sub.C():
				l.invalidate()
			}
		}
	}()
}

// parseLocalLinks reads /rest/system/connections: a connected device is
// local when its primary and every secondary link are local.
func parseLocalLinks(body []byte) (map[protocol.DeviceID]bool, error) {
	type link struct {
		IsLocal bool `json:"isLocal"`
	}
	var resp struct {
		Connections map[string]struct {
			Connected bool   `json:"connected"`
			Primary   *link  `json:"primary"`
			Secondary []link `json:"secondary"`
		} `json:"connections"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, err
	}
	local := make(map[protocol.DeviceID]bool)
	for key, c := range resp.Connections {
		id, err := protocol.DeviceIDFromString(key)
		if err != nil || !c.Connected || c.Primary == nil || !c.Primary.IsLocal {
			continue
		}
		all := true
		for _, s := range c.Secondary {
			all = all && s.IsLocal
		}
		local[id] = all
	}
	return local, nil
}

var linksClient = &http.Client{Timeout: 5 * time.Second}

// readLocalLinks asks this instance's REST API, which reports Syncthing's
// own classification of each connection.
func (r *running) readLocalLinks() (map[protocol.DeviceID]bool, error) {
	addr := r.apiAddr.Load()
	if addr == nil {
		return nil, errors.New("REST API not listening")
	}
	req, err := http.NewRequest(http.MethodGet, "http://"+addr.String()+"/rest/system/connections", nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-API-Key", r.apiKey)
	resp, err := linksClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("connections: HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	if err != nil {
		return nil, err
	}
	return parseLocalLinks(body)
}

// allowPeer applies SetLocalOnly to a block request's provider.
func (r *running) allowPeer(id protocol.DeviceID) bool {
	return !r.localOnly.Load() || r.links.isLocal(id)
}

// SetLocalOnly restricts block requests of this session's downloads, also
// the running one, to devices that Syncthing reaches only through local
// connections. Others are skipped until they qualify again or this is
// turned off.
func SetLocalOnly(on bool) (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return errStopped
	}
	instance.localOnly.Store(on)
	return nil
}
