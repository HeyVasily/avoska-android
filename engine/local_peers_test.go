//go:build noassets

package engine

import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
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

type testRelay struct {
	uri    string
	status string
}

// relayCounters are the relay's own counters (cmd/strelaysrv status.go).
type relayCounters struct {
	NumConnections int64 `json:"numConnections"`
	NumProxies     int64 `json:"numProxies"`
	BytesProxied   int64 `json:"bytesProxied"`
}

func (r *testRelay) counters(t *testing.T) relayCounters {
	t.Helper()
	resp, err := httpClient.Get("http://" + r.status + "/status")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var c relayCounters
	if err := json.NewDecoder(resp.Body).Decode(&c); err != nil {
		t.Fatal(err)
	}
	return c
}

// startRelay runs a private relay on loopback, with its status server.
func startRelay(t *testing.T) *testRelay {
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
	status := freeAddr(t)
	cmd := exec.Command(bin, "-listen", addr, "-keys", dir, "-pools=", "-status-srv="+status, "-protocol", "tcp4")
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
	waitFor(t, waitTimeout, "relay status", func() bool {
		resp, err := httpClient.Get("http://" + status + "/status")
		if err == nil {
			resp.Body.Close()
		}
		return err == nil
	})
	return &testRelay{uri: "relay://" + addr + "/?id=" + protocol.NewDeviceID(cert.Certificate[0]).String(), status: status}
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
	relay := startRelay(t).uri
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
	relay := startRelay(t).uri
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

// startBridgePhone starts the phone as the app does, through the bridge,
// and returns how long Start took.
func startBridgePhone(t *testing.T, p *pair, relay string, localOnly bool) time.Duration {
	t.Helper()
	return startBridgeNetwork(t, p, fmt.Sprintf(`{"listenAddresses":["tcp://%s"],"discoveryServers":[],"relayServers":[%q],"localOnly":%v}`,
		p.phone.bepAddr, relay, localOnly))
}

// startBridgeNetwork starts the phone through the bridge with these network
// options and returns how long Start took.
func startBridgeNetwork(t *testing.T, p *pair, network string) time.Duration {
	t.Helper()
	t0 := time.Now()
	if err := bridge.Start(p.phone.home, network, ""); err != nil {
		t.Fatal(err)
	}
	took := time.Since(t0)
	p.phone.usingBridge = true
	p.phone.apiAddr, p.phone.apiKey = bridge.APIAddress(), bridge.APIKey()
	p.phone.waitAPI()
	return took
}

// localOnlyPair: a computer that listens directly and on the relay, and a
// phone in the bridge that knows it by the addresses and redials every 5
// seconds. The phone's folder ignores everything; downloads go through the
// bridge.
func localOnlyPair(t *testing.T, relay string, files map[string][]byte, addresses func(computer *node) []string, localOnly bool) *pair {
	t.Helper()
	return relayPairWithFiles(t, relay, files,
		func(cfg *config.Configuration, c *node) {
			cfg.Options.ReconnectIntervalS = 5
			setAddresses(cfg, c, addresses(c))
			for i := range cfg.Folders {
				cfg.Folders[i].Paused = true
			}
		},
		func(p *pair) {
			startBridgePhone(t, p, relay, localOnly)
			p.phone.setIgnoreAll()
			p.phone.patchFolder(map[string]any{"paused": false})
		})
}

// redialHold is two of the phone's redial intervals.
const redialHold = 12 * time.Second

// holdDisconnected checks for redialHold that the phone stays disconnected,
// the job (if any) keeps running with at most ceiling bytes, what its local
// link delivered, and the relay carries nothing.
func holdDisconnected(t *testing.T, p *pair, id string, ceiling int64, relay *testRelay, before relayCounters) {
	t.Helper()
	for end := time.Now().Add(redialHold); time.Now().Before(end); time.Sleep(250 * time.Millisecond) {
		if c := p.phone.connectionsTo(p.peer); c.Connected {
			t.Fatalf("local-only session connected through %+v", c.all())
		}
		if c := p.peer.connectionsTo(p.phone); c.Connected {
			t.Fatalf("computer connected to the local-only session through %+v", c.all())
		}
		if id == "" {
			continue
		}
		if progress := readProgress(t, id); progress.State != "running" || progress.BytesDone > ceiling {
			t.Fatalf("job has more than the %d bytes its local link delivered: %+v", ceiling, progress)
		}
	}
	if relay == nil {
		return
	}
	if now := relay.counters(t); now.BytesProxied != before.BytesProxied || now.NumProxies != before.NumProxies {
		t.Fatalf("relay counters moved: %+v, before %+v", now, before)
	}
}

// TestLocalOnlySessionNeverUsesTheRelay: a computer reached only through a
// relay serves a normal session there (the control), while a local-only
// session never connects to it: the job stays at zero bytes and the relay
// proxies nothing, over two redial intervals.
func TestLocalOnlySessionNeverUsesTheRelay(t *testing.T) {
	relay := startRelay(t)
	first, second := randomData(41, 2<<20), randomData(42, 2<<20)
	p := localOnlyPair(t, relay.uri, map[string][]byte{"first.bin": first, "second.bin": second},
		func(*node) []string { return []string{relay.uri} }, false)
	p.peer.scan()
	p.waitIndex()
	if c := p.phone.connectionsTo(p.peer); !c.onlyRelay() {
		t.Fatalf("phone reaches the computer through %+v, want only the relay", c.all())
	}
	joined := relay.counters(t)
	if joined.NumConnections < 1 || joined.NumProxies < 1 {
		t.Fatalf("the relay carries no session: %+v", joined)
	}
	root := p.phone.downloadTempDir()
	finishedDownload(t, startDownload(t, root, "first.bin"))
	assertFile(t, root, "first.bin", first)
	control := relay.counters(t)
	if control.BytesProxied-joined.BytesProxied < int64(len(first)) {
		t.Fatalf("relay proxied %d bytes for a %d-byte file", control.BytesProxied-joined.BytesProxied, len(first))
	}
	result(t, "normal session over the relay: %d bytes proxied for %d", control.BytesProxied-joined.BytesProxied, len(first))

	p.phone.stop()
	waitFor(t, waitTimeout, "relay session closed", func() bool {
		return relay.counters(t).NumProxies == 0 && !p.peer.connectionsTo(p.phone).Connected
	})
	startBridgePhone(t, p, relay.uri, true)
	before := relay.counters(t)
	id := startDownload(t, root, "second.bin")
	holdDisconnected(t, p, id, 0, relay, before)
	if progress := readProgress(t, id); progress.BytesDone != 0 {
		t.Fatalf("local-only job through the relay: %+v", progress)
	}
	result(t, "local-only session over %v: not connected, 0 bytes, relay %+v", redialHold, relay.counters(t))
}

// TestLocalOnlyHandoffWaitsForTheLocalLink: a local-only session that loses
// its direct link does not fall back to the relay the computer is also on;
// the job waits and finishes once the direct link is back. It also measures
// the session restarts that enter and leave local-only mode.
func TestLocalOnlyHandoffWaitsForTheLocalLink(t *testing.T) {
	relay := startRelay(t)
	movie := randomData(43, 8<<20)
	proxy := startProxy(t, "127.0.0.1:0", 50*time.Millisecond)
	p := localOnlyPair(t, relay.uri, map[string][]byte{"movie.bin": movie}, func(c *node) []string {
		proxy.setTarget(c.bepAddr)
		return []string{relay.uri, "tcp://" + proxy.addr}
	}, false)
	p.peer.scan()
	p.waitIndex()
	if c := p.phone.connectionsTo(p.peer); !c.onlyDirectLocal() {
		t.Fatalf("normal session connected through %+v, want the direct link", c.all())
	}

	restart := func(localOnly bool) {
		t0 := time.Now()
		stopped := p.phone.stop()
		started := startBridgePhone(t, p, relay.uri, localOnly)
		connected := waitFor(t, waitTimeout, "reconnect after the restart", func() bool { return p.phone.connectionsTo(p.peer).onlyDirectLocal() })
		result(t, "restart into local-only=%v: stop %v, start %v, reconnected %v after start, total %v", localOnly,
			stopped.Round(time.Millisecond), started.Round(time.Millisecond), connected.Round(time.Millisecond), time.Since(t0).Round(time.Millisecond))
	}
	restart(true)

	before := relay.counters(t)
	root := p.phone.downloadTempDir()
	id := startDownload(t, root, "movie.bin")
	waitFor(t, waitTimeout, "first bytes over the direct link", func() bool { return readProgress(t, id).BytesDone > 0 })
	proxy.stop()
	// Blocks received before the close may still be written; the proxy's count bounds them.
	delivered := proxy.delivered.Load()
	waitFor(t, waitTimeout, "the direct link closes on both sides", func() bool {
		return !p.phone.connectionsTo(p.peer).Connected && !p.peer.connectionsTo(p.phone).Connected
	})
	holdDisconnected(t, p, id, delivered, relay, before)
	frozen := readProgress(t, id).BytesDone
	proxy.restart(t)
	finishedDownload(t, id)
	assertFile(t, root, "movie.bin", movie)
	if now := relay.counters(t); now.BytesProxied != before.BytesProxied || now.NumProxies != 0 {
		t.Fatalf("relay counters moved: %+v, before %+v", now, before)
	}
	result(t, "handoff: job held at %d of %d bytes (local link delivered %d) for %v without a direct link; relay %+v", frozen, len(movie), delivered, redialHold, relay.counters(t))
	restart(false)
}

// TestLocalOnlyConnectsOnlyInsideTheNamedNetworks: the phone has two local
// networks, the Wi-Fi it uses (127.0.0.1) and its own hotspot (127.0.0.2). A
// local-only session reaches the computer over either; one that names the
// hotspot neither dials nor accepts the computer on the Wi-Fi, and connects
// once the computer is reachable on the hotspot.
func TestLocalOnlyConnectsOnlyInsideTheNamedNetworks(t *testing.T) {
	setLocalNetworks(t, `["127.0.0.1/32","127.0.0.2/32"]`)
	relay := startRelay(t)
	clip := randomData(44, 1<<20)
	proxy := startProxy(t, "127.0.0.2:0", 0)
	p := localOnlyPair(t, relay.uri, map[string][]byte{"clip.bin": clip}, func(c *node) []string {
		proxy.setTarget(c.bepAddr)
		return []string{"tcp://" + c.bepAddr}
	}, true)
	waitFor(t, waitTimeout, "the computer connects over the Wi-Fi", func() bool { return p.phone.connectionsTo(p.peer).Connected })
	p.peer.scan()
	p.phone.stop()
	waitFor(t, waitTimeout, "the computer sees the phone leave", func() bool { return !p.peer.connectionsTo(p.phone).Connected })
	startBridgeNetwork(t, p, fmt.Sprintf(`{"listenAddresses":["tcp://%s"],"relayServers":[%q],"localOnly":true,"localNetworks":["127.0.0.2/32"]}`,
		p.phone.bepAddr, relay.uri))
	holdDisconnected(t, p, "", 0, relay, relay.counters(t))

	if err := p.phone.do("PATCH", "/rest/config/devices/"+p.peer.id.String(),
		map[string]any{"addresses": []string{"tcp://" + proxy.addr}}, nil); err != nil {
		t.Fatal(err)
	}
	p.waitIndex()
	var device config.DeviceConfiguration
	if err := p.phone.do("GET", "/rest/config/devices/"+p.peer.id.String(), nil, &device); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(device.AllowedNetworks, []string{"127.0.0.2/32"}) {
		t.Fatalf("an address change dropped the allow list: %v", device.AllowedNetworks)
	}
	root := p.phone.downloadTempDir()
	finishedDownload(t, startDownload(t, root, "clip.bin"))
	assertFile(t, root, "clip.bin", clip)
}

// setLocalNetworks makes the next local-only starts allow these networks.
func setLocalNetworks(t *testing.T, networksJSON string) {
	t.Helper()
	if err := bridge.SetLocalNetworksForTest(networksJSON); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = bridge.SetLocalNetworksForTest("") })
}

// listenerPair starts a computer that listens only on computerListen and
// knows the phone at phoneListen, and prepares a bridge phone that listens
// only on phoneListen and has no address for the computer. Both redial every
// 5 seconds; discovery and relays are off.
func listenerPair(t *testing.T, computerListen, phoneListen func(*node) string) *pair {
	t.Helper()
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	pc := p.peer.baseConfig(p.phone)
	pc.Options.RawListenAddresses = []string{computerListen(p.peer)}
	pc.Options.ReconnectIntervalS = 5
	setAddresses(&pc, p.phone, []string{phoneListen(p.phone)})
	p.peer.writeConfig(pc)
	fc := p.phone.baseConfig(p.peer)
	fc.Options.ReconnectIntervalS = 5
	setAddresses(&fc, p.peer, []string{"dynamic"})
	p.phone.writeConfig(fc)
	t.Cleanup(func() {
		if t.Failed() {
			out, _ := os.ReadFile(filepath.Join(p.peer.home, "process.log"))
			t.Logf("computer log:\n%s", out)
		}
	})
	p.peer.startSubprocess()
	return p
}

func listenOptions(listen string, localOnly bool) string {
	return fmt.Sprintf(`{"listenAddresses":[%q],"discoveryServers":[],"relayServers":[],"localOnly":%v}`, listen, localOnly)
}

// TestLocalOnlyPhoneAcceptsOnlyTCP: the phone is configured to listen on TCP
// and QUIC, and the computer knows only its QUIC address. A local-only
// session, whose local networks include the computer, listens on TCP only, so
// the computer's QUIC dial never connects; a normal session then accepts it
// over QUIC (the control). A QUIC connection can move to another address
// after admission.
func TestLocalOnlyPhoneAcceptsOnlyTCP(t *testing.T) {
	setLocalNetworks(t, `["127.0.0.0/8"]`)
	quic := fmt.Sprintf("quic://127.0.0.1:%d", freeUDPPort(t))
	p := listenerPair(t, func(n *node) string { return "tcp://" + n.bepAddr }, func(*node) string { return quic })
	network := func(localOnly bool) string {
		return fmt.Sprintf(`{"listenAddresses":[%q,%q],"discoveryServers":[],"relayServers":[],"localOnly":%v}`,
			"tcp://"+p.phone.bepAddr, quic, localOnly)
	}
	startBridgeNetwork(t, p, network(true))
	holdDisconnected(t, p, "", 0, nil, relayCounters{})
	p.phone.stop()
	startBridgeNetwork(t, p, network(false))
	lag := waitFor(t, waitTimeout, "the normal session accepts the QUIC dial", func() bool {
		c := p.phone.connectionsTo(p.peer)
		return c.Connected && c.Primary.Type == "quic-server"
	})
	result(t, "QUIC dial not accepted by the local-only session for %v; accepted by the normal session after %v",
		redialHold, lag.Round(time.Millisecond))
}

// TestLocalOnlyAcceptsOnlyInsideTheLocalNetworks: the phone is the listener
// and only the computer knows an address. A local-only session whose local
// networks exclude the computer's source address refuses its dial; one that
// includes it accepts the same dial.
func TestLocalOnlyAcceptsOnlyInsideTheLocalNetworks(t *testing.T) {
	tcp := func(n *node) string { return "tcp://" + n.bepAddr }
	p := listenerPair(t, tcp, tcp)
	setLocalNetworks(t, `["127.0.0.2/32"]`)
	startBridgeNetwork(t, p, listenOptions(tcp(p.phone), true))
	holdDisconnected(t, p, "", 0, nil, relayCounters{})
	p.phone.stop()
	setLocalNetworks(t, `["127.0.0.1/32"]`)
	startBridgeNetwork(t, p, listenOptions(tcp(p.phone), true))
	lag := waitFor(t, waitTimeout, "the computer's dial is accepted", func() bool {
		c := p.phone.connectionsTo(p.peer)
		return c.Connected && c.Primary.Type == "tcp-server"
	})
	result(t, "dial from 127.0.0.1 refused while 127.0.0.2/32 is allowed for %v; accepted %v after 127.0.0.1/32 is allowed",
		redialHold, lag.Round(time.Millisecond))
}

// proxy forwards TCP connections to a target, optionally pausing after each
// 32 KiB towards the client, and can drop everything and come back on the
// same address.
type proxy struct {
	addr  string
	pause time.Duration

	// delivered counts the bytes sent towards clients, each counted before
	// its write; after stop it bounds what any client received.
	delivered atomic.Int64

	mu     sync.Mutex
	target string
	ln     net.Listener
	conns  []net.Conn
}

func startProxy(t *testing.T, listen string, pause time.Duration) *proxy {
	t.Helper()
	ln, err := net.Listen("tcp4", listen)
	if err != nil {
		t.Fatal(err)
	}
	p := &proxy{addr: ln.Addr().String(), pause: pause}
	p.serve(ln)
	t.Cleanup(p.stop)
	return p
}

func (p *proxy) setTarget(target string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.target = target
}

func (p *proxy) serve(ln net.Listener) {
	p.mu.Lock()
	p.ln = ln
	p.mu.Unlock()
	go func() {
		for {
			client, err := ln.Accept()
			if err != nil {
				return
			}
			p.mu.Lock()
			target := p.target
			p.mu.Unlock()
			server, err := net.Dial("tcp4", target)
			if err != nil {
				client.Close()
				continue
			}
			p.mu.Lock()
			p.conns = append(p.conns, client, server)
			p.mu.Unlock()
			go func() { _, _ = io.Copy(server, client); server.Close() }()
			go func() {
				buf := make([]byte, 32<<10)
				for {
					n, err := server.Read(buf)
					if n > 0 {
						p.delivered.Add(int64(n))
						if _, werr := client.Write(buf[:n]); werr != nil {
							break
						}
						time.Sleep(p.pause)
					}
					if err != nil {
						break
					}
				}
				client.Close()
			}()
		}
	}()
}

// stop closes the listener and every forwarded connection.
func (p *proxy) stop() {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.ln != nil {
		p.ln.Close()
		p.ln = nil
	}
	for _, c := range p.conns {
		c.Close()
	}
	p.conns = nil
}

func (p *proxy) restart(t *testing.T) {
	t.Helper()
	ln, err := net.Listen("tcp4", p.addr)
	if err != nil {
		t.Fatal(err)
	}
	p.serve(ln)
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
func localAnnouncement(id protocol.DeviceID, addresses ...string) []byte {
	packet := binary.BigEndian.AppendUint32(nil, discover.Magic)
	packet = protowire.AppendBytes(protowire.AppendTag(packet, 1, protowire.BytesType), id[:])
	for _, address := range addresses {
		packet = protowire.AppendString(protowire.AppendTag(packet, 2, protowire.BytesType), address)
	}
	return packet
}
