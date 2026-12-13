//go:build noassets

package engine

import (
	"encoding/binary"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/discover"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/syncthing"
	"google.golang.org/protobuf/encoding/protowire"
)

// relayBinEnv names the relay server binary that dev/test-engine.sh builds
// from the pinned module (cmd/strelaysrv).
const relayBinEnv = "ENGINE_RELAY_BIN"

// startRelay runs a private relay on loopback and returns its relay:// URL.
func startRelay(t *testing.T) string {
	t.Helper()
	bin := os.Getenv(relayBinEnv)
	if bin == "" {
		t.Fatalf("%s is not set; run the suite with dev/test-engine.sh", relayBinEnv)
	}
	dir := t.TempDir()
	cert, err := syncthing.GenerateCertificate(filepath.Join(dir, "cert.pem"), filepath.Join(dir, "key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	addr := freeAddr(t)
	logf, err := os.Create(filepath.Join(dir, "relay.log"))
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(bin, "-listen", addr, "-keys", dir, "-pools=", "-status-srv=", "-protocol", "tcp4")
	cmd.Stdout = logf
	cmd.Stderr = logf
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
		logf.Close()
		if t.Failed() {
			if out, err := os.ReadFile(logf.Name()); err == nil {
				t.Logf("relay log:\n%s", out)
			}
		}
	})
	// The computer's relay client backs off for a while after a refused
	// connection, so it starts only once the relay accepts connections.
	waitFor(t, waitTimeout, "relay listening", func() bool {
		c, err := net.Dial("tcp4", addr)
		if err == nil {
			c.Close()
		}
		return err == nil
	})
	return "relay://" + addr + "/?id=" + protocol.NewDeviceID(cert.Certificate[0]).String()
}

type connectionInfo struct {
	Type    string `json:"type"`
	IsLocal bool   `json:"isLocal"`
}

type deviceConnections struct {
	Connected bool             `json:"connected"`
	Primary   connectionInfo   `json:"primary"`
	Secondary []connectionInfo `json:"secondary"`
}

// connectionsTo returns how n is connected to d, as /rest/system/connections
// reports it to the app.
func (n *node) connectionsTo(d *node) deviceConnections {
	var resp struct {
		Connections map[string]deviceConnections `json:"connections"`
	}
	if err := n.do("GET", "/rest/system/connections", nil, &resp); err != nil {
		return deviceConnections{}
	}
	return resp.Connections[d.id.String()]
}

func (c deviceConnections) all() []connectionInfo {
	if !c.Connected {
		return nil
	}
	return append([]connectionInfo{c.Primary}, c.Secondary...)
}

// onlyDirectLocal reports a connection whose every link is a direct one that
// Syncthing marks as local.
func (c deviceConnections) onlyDirectLocal() bool {
	links := c.all()
	for _, l := range links {
		if !l.IsLocal || strings.HasPrefix(l.Type, "relay-") {
			return false
		}
	}
	return len(links) > 0
}

func (c deviceConnections) onlyRelay() bool {
	links := c.all()
	for _, l := range links {
		if l.IsLocal || !strings.HasPrefix(l.Type, "relay-") {
			return false
		}
	}
	return len(links) > 0
}

func setAddresses(cfg *config.Configuration, d *node, addresses []string) {
	for i := range cfg.Devices {
		if cfg.Devices[i].DeviceID == d.id {
			cfg.Devices[i].Addresses = addresses
			return
		}
	}
	panic("device not configured")
}

// relayPair starts a computer that listens directly and on the relay, and a
// phone that knows the computer by the addresses phoneCfg sets. The computer
// cannot dial the phone, so the phone's choice decides the link. A nil
// startPhone starts the phone in process.
func relayPair(t *testing.T, relay string, phoneCfg func(cfg *config.Configuration, computer *node), startPhone func(*pair)) *pair {
	t.Helper()
	return relayPairWithFiles(t, relay, nil, phoneCfg, startPhone)
}

func relayPairWithFiles(t *testing.T, relay string, files map[string][]byte, phoneCfg func(cfg *config.Configuration, computer *node), startPhone func(*pair)) *pair {
	t.Helper()
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	for name, data := range files {
		p.peer.writeFile(name, data)
	}

	pc := p.peer.baseConfig(p.phone)
	pc.Options.RelaysEnabled = true
	pc.Options.RawListenAddresses = []string{"tcp://" + p.peer.bepAddr, relay}
	setAddresses(&pc, p.phone, []string{"dynamic"})
	p.peer.folderConfig(&pc, config.FolderTypeSendReceive, p.phone)
	p.peer.writeConfig(pc)

	fc := p.phone.baseConfig(p.peer)
	fc.Options.RelaysEnabled = true
	phoneCfg(&fc, p.peer)
	p.phone.folderConfig(&fc, config.FolderTypeReceiveOnly, p.peer)
	p.phone.writeConfig(fc)

	t.Cleanup(func() {
		if t.Failed() {
			out, _ := os.ReadFile(filepath.Join(p.peer.home, "process.log"))
			t.Logf("computer log:\n%s", out)
		}
	})
	p.peer.startSubprocess()
	// The relay reports no join, so the phone may dial before the computer
	// joined. On loopback a session join can also arrive before the relay's
	// session goroutine listens for it, and the relay answers "already
	// connected" (cmd/strelaysrv session.AddConnection). Syncthing's initial
	// redials, 5 to 32 seconds apart, recover from both.
	if startPhone == nil {
		p.phone.startInProcess()
	} else {
		startPhone(p)
	}
	return p
}

// TestLocalAddressPreferredOverRelay: a computer the phone can reach both
// directly and through a relay is connected directly, and Syncthing reports
// that connection as local. The relay is not used, also after a redial
// interval.
func TestLocalAddressPreferredOverRelay(t *testing.T) {
	relay := startRelay(t)
	p := relayPair(t, relay, func(cfg *config.Configuration, c *node) {
		cfg.Options.ReconnectIntervalS = 5
		setAddresses(cfg, c, []string{relay, "tcp://" + c.bepAddr})
	}, nil)
	lag := waitFor(t, waitTimeout, "connection on both sides", func() bool {
		return p.phone.connectionsTo(p.peer).Connected && p.peer.connectionsTo(p.phone).Connected
	})
	held := time.Now().Add(7 * time.Second)
	for time.Now().Before(held) {
		for _, c := range []deviceConnections{p.phone.connectionsTo(p.peer), p.peer.connectionsTo(p.phone)} {
			if !c.onlyDirectLocal() {
				t.Fatalf("connected through %+v, want only a direct local link", c.all())
			}
		}
		time.Sleep(250 * time.Millisecond)
	}
	result(t, "direct local connection after %v: %+v", lag.Round(time.Millisecond), p.phone.connectionsTo(p.peer).all())
}

// TestRelayConnectionUpgradesToLocalAddress: a phone connected through a
// relay moves to the computer's address once local discovery reports it, and
// the relay link closes. The relay link itself is reported as not local.
// Syncthing's default redial timing applies.
func TestRelayConnectionUpgradesToLocalAddress(t *testing.T) {
	relay := startRelay(t)
	port := freeUDPPort(t)
	p := relayPair(t, relay, func(cfg *config.Configuration, c *node) {
		cfg.Options.LocalAnnEnabled = true
		cfg.Options.LocalAnnPort = port
		setAddresses(cfg, c, []string{relay, "dynamic"})
	}, nil)
	relayed := waitFor(t, waitTimeout, "relay connection", func() bool { return p.phone.connectionsTo(p.peer).onlyRelay() })
	result(t, "relay connection after %v", relayed.Round(time.Millisecond))
	waitFor(t, waitTimeout, "computer sees the relay connection", func() bool { return p.peer.connectionsTo(p.phone).Connected })
	if c := p.peer.connectionsTo(p.phone); !c.onlyRelay() {
		t.Fatalf("computer sees %+v, want only a relay link that is not local", c.all())
	}

	sender, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer sender.Close()
	packet := localAnnouncement(p.peer.id, "tcp://"+p.peer.bepAddr)
	t0 := time.Now()
	var sent time.Time
	waitFor(t, waitTimeout, "upgrade to the local address", func() bool {
		// Like the computer's beacon, only more often.
		if time.Since(sent) > 2*time.Second {
			if _, err := sender.WriteToUDP(packet, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}); err != nil {
				t.Fatal(err)
			}
			sent = time.Now()
		}
		return p.phone.connectionsTo(p.peer).onlyDirectLocal()
	})
	result(t, "relay replaced by %+v %v after the first announcement", p.phone.connectionsTo(p.peer).all(), time.Since(t0).Round(time.Millisecond))
	waitFor(t, waitTimeout, "computer sees only the local link", func() bool { return p.peer.connectionsTo(p.phone).onlyDirectLocal() })
}

// TestLocalOnlyDownloadUsesOnlyLocalLinks: with SetLocalOnly the bridge
// sends no block request for a sync job to a computer that Syncthing
// reaches through a relay, and downloads from it once it is reached
// locally. Other jobs use the relay.
func TestLocalOnlyDownloadUsesOnlyLocalLinks(t *testing.T) {
	relay := startRelay(t)
	first, second, single := randomData(41, 3<<20), randomData(42, 3<<20), randomData(43, 1<<20)
	p := relayPairWithFiles(t, relay, map[string][]byte{"first.bin": first, "second.bin": second, "single.bin": single},
		func(cfg *config.Configuration, c *node) {
			setAddresses(cfg, c, []string{relay})
			for i := range cfg.Folders {
				cfg.Folders[i].Paused = true
			}
		},
		func(p *pair) {
			network := fmt.Sprintf(`{"listenAddresses":["tcp://%s"],"discoveryServers":[],"relayServers":[%q]}`, p.phone.bepAddr, relay)
			if err := bridge.Start(p.phone.home, network, ""); err != nil {
				t.Fatal(err)
			}
			p.phone.usingBridge = true
			p.phone.apiAddr, p.phone.apiKey = bridge.APIAddress(), bridge.APIKey()
			p.phone.waitAPI()
			p.phone.setIgnoreAll()
			p.phone.patchFolder(map[string]any{"paused": false})
		})
	p.peer.scan()
	p.waitIndex()
	if c := p.phone.connectionsTo(p.peer); !c.onlyRelay() {
		t.Fatalf("phone reaches the computer through %+v, want only the relay", c.all())
	}

	if err := bridge.SetLocalOnly(true); err != nil {
		t.Fatal(err)
	}
	root := p.phone.downloadTempDir()
	id := startDownload(t, root, "first.bin")
	held := time.Now().Add(5 * time.Second)
	for time.Now().Before(held) {
		if progress := readProgress(t, id); progress.State != "running" || progress.BytesDone != 0 {
			t.Fatalf("local-only download through the relay: %+v", progress)
		}
		time.Sleep(250 * time.Millisecond)
	}
	if err := bridge.SetLocalOnly(false); err != nil {
		t.Fatal(err)
	}
	finishedDownload(t, id)
	assertFile(t, root, "first.bin", first)

	if err := bridge.SetLocalOnly(true); err != nil {
		t.Fatal(err)
	}
	id, err := bridge.StartDownload(folderID, `["single.bin"]`, root, false)
	if err != nil {
		t.Fatal(err)
	}
	finishedDownload(t, id)
	assertFile(t, root, "single.bin", single)

	if err := p.phone.do("PATCH", "/rest/config/devices/"+p.peer.id.String(),
		map[string]any{"addresses": []string{relay, "tcp://" + p.peer.bepAddr}}, nil); err != nil {
		t.Fatal(err)
	}
	waitFor(t, waitTimeout, "upgrade to the local address", func() bool { return p.phone.connectionsTo(p.peer).onlyDirectLocal() })
	finishedDownload(t, startDownload(t, root, "second.bin"))
	assertFile(t, root, "second.bin", second)
}

func freeUDPPort(t *testing.T) int {
	t.Helper()
	socket, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	return socket.LocalAddr().(*net.UDPAddr).Port
}

// localAnnouncement is the packet a device's local discovery beacon sends.
func localAnnouncement(id protocol.DeviceID, address string) []byte {
	packet := binary.BigEndian.AppendUint32(nil, discover.Magic)
	packet = protowire.AppendBytes(protowire.AppendTag(packet, 1, protowire.BytesType), id[:])
	return protowire.AppendString(protowire.AppendTag(packet, 2, protowire.BytesType), address)
}
