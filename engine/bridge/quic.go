//go:build noassets

package bridge

import (
	"sync"
	_ "unsafe" // go:linkname

	_ "github.com/syncthing/syncthing/lib/connections"
)

// Syncthing keeps its dialers and listeners in two package maps keyed by
// address scheme, and has no option to turn QUIC off. A local-only session
// gives the QUIC schemes the entries Syncthing itself uses for the
// deprecated KCP protocol: their factories report an unsupported protocol,
// so Syncthing neither dials nor listens on QUIC and logs that only at debug
// level. A QUIC connection could move to another address after admission
// (connection migration), which allowedNetworks does not check again.
//
// The maps are only read by a running instance, and every swap happens
// while none runs. Entries are copied between keys of the same map and
// never called here, so the element type below only needs the layout of
// Syncthing's factory interfaces.

type factory interface{ opaque() }

//go:linkname syncthingDialers github.com/syncthing/syncthing/lib/connections.dialers
var syncthingDialers map[string]factory

//go:linkname syncthingListeners github.com/syncthing/syncthing/lib/connections.listeners
var syncthingListeners map[string]factory

var (
	quicSchemes   = []string{"quic", "quic4", "quic6"}
	quicOnce      sync.Once
	quicDialers   map[string]factory
	quicListeners map[string]factory
)

// useQUIC turns Syncthing's QUIC dialers and listeners on or off for the
// next instance. Call it only while no instance runs.
func useQUIC(on bool) {
	quicOnce.Do(func() {
		quicDialers, quicListeners = map[string]factory{}, map[string]factory{}
		for _, scheme := range quicSchemes {
			quicDialers[scheme] = syncthingDialers[scheme]
			quicListeners[scheme] = syncthingListeners[scheme]
		}
	})
	for _, scheme := range quicSchemes {
		if on {
			syncthingDialers[scheme] = quicDialers[scheme]
			syncthingListeners[scheme] = quicListeners[scheme]
		} else {
			syncthingDialers[scheme] = syncthingDialers["kcp"]
			syncthingListeners[scheme] = syncthingListeners["kcp"]
		}
	}
}

// quicEnabled reports whether the QUIC entries are Syncthing's own.
func quicEnabled() bool {
	if quicDialers == nil {
		return true
	}
	for _, scheme := range quicSchemes {
		if syncthingDialers[scheme] != quicDialers[scheme] || syncthingListeners[scheme] != quicListeners[scheme] {
			return false
		}
	}
	return true
}
