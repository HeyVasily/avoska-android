//go:build noassets

package bridge

import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"slices"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/discover"
	"github.com/syncthing/syncthing/lib/protocol"
	"google.golang.org/protobuf/encoding/protowire"
)

// directSchemes are the address schemes AnnounceKnown passes on: a relay
// address needs the computer's current relay session, which only discovery
// knows.
var directSchemes = []string{"tcp", "tcp4", "tcp6", "quic", "quic4", "quic6"}

// AnnounceKnown hands Syncthing's local discovery the addresses each
// configured device last connected on, as the device's own announcement would,
// so the next dial tries them without waiting for an announcement or a global
// lookup. knownJSON maps device IDs to address URLs. The entry lives in the
// discovery cache only, for Syncthing's local cache lifetime (90 seconds); the
// device's configured addresses stay as they are. Unconfigured devices, this
// device, relay and unparsable addresses are skipped. Nothing is sent while
// local discovery is off. A wrong address fails its dial, and Syncthing goes on
// with discovery as before.
func AnnounceKnown(knownJSON string) (err error) {
	defer recoverTo(&err)
	var known map[string][]string
	if err := json.Unmarshal([]byte(knownJSON), &known); err != nil {
		return fmt.Errorf("known addresses: %w", err)
	}
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return errStopped
	}
	options := instance.cfg.Options()
	if !options.LocalAnnEnabled || options.LocalAnnPort <= 0 {
		return nil
	}
	devices := instance.cfg.Devices()
	var packets [][]byte
	for text, addresses := range known {
		id, err := protocol.DeviceIDFromString(text)
		if err != nil || id.String() == instance.myID {
			continue
		}
		if _, ok := devices[id]; !ok {
			continue
		}
		if direct := directAddresses(addresses); len(direct) > 0 {
			packets = append(packets, localAnnouncement(id, direct))
		}
	}
	if len(packets) == 0 {
		return nil
	}
	socket, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return err
	}
	defer socket.Close()
	target := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: options.LocalAnnPort}
	for _, packet := range packets {
		if _, err := socket.WriteToUDP(packet, target); err != nil {
			return err
		}
	}
	return nil
}

// directAddresses keeps the direct addresses with an IP and a port.
func directAddresses(addresses []string) []string {
	var direct []string
	for _, address := range addresses {
		u, err := url.Parse(address)
		if err != nil || !slices.Contains(directSchemes, u.Scheme) {
			continue
		}
		host, port, err := net.SplitHostPort(u.Host)
		if err != nil || port == "" || port == "0" {
			continue
		}
		if ip := net.ParseIP(host); ip == nil || ip.IsUnspecified() {
			continue
		}
		direct = append(direct, u.Scheme+"://"+u.Host)
	}
	return direct
}

// localAnnouncement is the packet of a device's local discovery beacon
// (lib/discover/local.go): the magic, then the Announce message with the
// device ID and its addresses.
func localAnnouncement(id protocol.DeviceID, addresses []string) []byte {
	packet := binary.BigEndian.AppendUint32(nil, discover.Magic)
	packet = protowire.AppendBytes(protowire.AppendTag(packet, 1, protowire.BytesType), id[:])
	for _, address := range addresses {
		packet = protowire.AppendString(protowire.AppendTag(packet, 2, protowire.BytesType), address)
	}
	return packet
}

// DialNow makes Syncthing dial every configured device that is not connected
// at once, instead of at its next redial, which can be a minute or more away.
// Syncthing dials a device at once when it is resumed, so DialNow pauses and
// resumes those devices; a connected or paused device is left alone, so no
// connection and no transfer is touched. Both changes stay within this call,
// which holds the bridge lock against Stop, and Syncthing writes the config at
// the earliest 5 seconds after a change, so config.xml keeps the devices
// unpaused. Global discovery keeps its own cache: a failed lookup is asked
// again only after a minute.
func DialNow() (err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance == nil {
		return errStopped
	}
	in := instance.app.Internals
	var paused []protocol.DeviceID
	if err := modify(instance.cfg, func(c *config.Configuration) {
		paused = nil
		for i := range c.Devices {
			d := &c.Devices[i]
			if d.Paused || d.DeviceID.String() == instance.myID || in.IsConnectedTo(d.DeviceID) {
				continue
			}
			d.Paused = true
			paused = append(paused, d.DeviceID)
		}
	}); err != nil {
		return err
	}
	if len(paused) == 0 {
		return nil
	}
	resume := func(c *config.Configuration) {
		for i := range c.Devices {
			if slices.Contains(paused, c.Devices[i].DeviceID) {
				c.Devices[i].Paused = false
			}
		}
	}
	// A device left paused would be saved so: retry a refused change.
	for attempt := 0; ; attempt++ {
		err := modify(instance.cfg, resume)
		if err == nil || attempt == resumeAttempts {
			return err
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// resumeAttempts bounds the retries of DialNow's resume, about a second.
const resumeAttempts = 100

// modify applies fn and waits until Syncthing's services took the change.
func modify(cfg config.Wrapper, fn func(*config.Configuration)) error {
	w, err := cfg.Modify(fn)
	if err != nil {
		return err
	}
	w.Wait()
	return nil
}
