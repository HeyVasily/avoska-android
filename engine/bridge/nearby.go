//go:build noassets

package bridge

import (
	"context"
	"time"

	"github.com/syncthing/syncthing/lib/protocol"
)

const (
	nearbyInterval = 2 * time.Second
	nearbyTimeout  = 2 * time.Second
)

type deviceLink struct {
	IsLocal bool `json:"isLocal"`
}

type deviceLinks struct {
	Connected bool         `json:"connected"`
	Primary   deviceLink   `json:"primary"`
	Secondary []deviceLink `json:"secondary"`
}

// nearby reports a device whose every link Syncthing marks as local: it picks
// the link of a request itself.
func (l deviceLinks) nearby() bool {
	if !l.Connected || !l.Primary.IsLocal {
		return false
	}
	for _, link := range l.Secondary {
		if !link.IsLocal {
			return false
		}
	}
	return true
}

// updateNearby reads which devices are connected over a local network, for the
// download scheduler. A failed read keeps the last answer: it only orders
// providers, so an old one costs traffic, never a download.
func (r *running) updateNearby(ctx context.Context) {
	ctx, cancel := context.WithTimeout(ctx, nearbyTimeout)
	defer cancel()
	var reply struct {
		Connections map[string]deviceLinks `json:"connections"`
	}
	if r.restGet(ctx, "/rest/system/connections", &reply) != nil {
		return
	}
	nearby := make(map[protocol.DeviceID]bool)
	for text, links := range reply.Connections {
		if id, err := protocol.DeviceIDFromString(text); err == nil && links.nearby() {
			nearby[id] = true
		}
	}
	r.downloads.nearby.Store(&nearby)
}

func (r *running) watchNearby(ctx context.Context) {
	ticker := time.NewTicker(nearbyInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			r.updateNearby(ctx)
		}
	}
}
