//go:build noassets

package engine

// The e2e harness sends the phone one local discovery announcement of the
// computer peer, since the emulator's network does not pass the host's
// broadcasts. The test binary in announcement mode writes that packet.

import (
	"fmt"
	"os"
	"strings"

	"github.com/syncthing/syncthing/lib/protocol"
)

const (
	// announceEnv holds "<device ID> <address>..." and announceToEnv the file to write.
	announceEnv   = "ENGINE_ANNOUNCE"
	announceToEnv = "ENGINE_ANNOUNCE_TO"
)

// writeAnnouncement runs the announcement mode of the test binary.
func writeAnnouncement(out, spec string) int {
	fields := strings.Fields(spec)
	if len(fields) < 2 {
		fmt.Fprintf(os.Stderr, "%s: want a device ID and addresses\n", announceEnv)
		return 2
	}
	id, err := protocol.DeviceIDFromString(fields[0])
	if err != nil {
		fmt.Fprintln(os.Stderr, "announcement:", err)
		return 2
	}
	if err := os.WriteFile(out, localAnnouncement(id, fields[1:]...), 0o644); err != nil {
		fmt.Fprintln(os.Stderr, "announcement:", err)
		return 1
	}
	return 0
}
