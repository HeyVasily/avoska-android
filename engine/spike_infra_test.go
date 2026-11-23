//go:build noassets

package engine

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/syncthing"
)

// infraIP is where the relay listens. stdiscosrv drops loopback addresses
// from announcements, so the relay needs a non-loopback address; inside the
// test namespace one from TEST-NET-1 is added to lo.
const infraIP = "192.0.2.10"

func ensureInfraIP(t *testing.T) {
	t.Helper()
	if l, err := net.Listen("tcp", infraIP+":0"); err == nil {
		l.Close()
		return
	}
	_ = exec.Command("ip", "addr", "add", infraIP+"/32", "dev", "lo").Run()
	l, err := net.Listen("tcp", infraIP+":0")
	if err != nil {
		t.Skipf("cannot use %s (run through dev/test-engine.sh in its namespace): %v", infraIP, err)
	}
	l.Close()
}

func infraBin(t *testing.T, name string) string {
	t.Helper()
	dir := os.Getenv("ENGINE_INFRA_BIN")
	if dir == "" {
		dir = filepath.Join("..", ".build", "engine", "infra")
	}
	p, err := filepath.Abs(filepath.Join(dir, name))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(p); err != nil {
		t.Skipf("%s not built (dev/test-engine.sh builds it with ENGINE_SPIKE=1): %v", name, err)
	}
	return p
}

// startDaemon runs a server binary until the test ends; output goes to a
// log file that the test reads back.
func startDaemon(t *testing.T, logPath, bin string, args ...string) {
	t.Helper()
	logf, err := os.Create(logPath)
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(bin, args...)
	cmd.Stdout, cmd.Stderr = logf, logf
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
		logf.Close()
	})
}

func keyPair(t *testing.T, dir string) protocol.DeviceID {
	t.Helper()
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	cert, err := syncthing.GenerateCertificate(filepath.Join(dir, "cert.pem"), filepath.Join(dir, "key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	return protocol.NewDeviceID(cert.Certificate[0])
}

// TestSpikeOwnRelayAndDiscovery covers item 7: strelaysrv and stdiscosrv
// from the pinned module, the computer reachable only through the relay and
// found only through our discovery server, no default servers configured.
func TestSpikeOwnRelayAndDiscovery(t *testing.T) {
	spikeOnly(t)
	relayBin, discoBin := infraBin(t, "strelaysrv"), infraBin(t, "stdiscosrv")
	ensureInfraIP(t)
	work := t.TempDir()

	relayID := keyPair(t, filepath.Join(work, "relay"))
	relayAddr := net.JoinHostPort(infraIP, strings.Split(freeAddr(t), ":")[1])
	startDaemon(t, filepath.Join(work, "relay.log"), relayBin,
		"-keys", filepath.Join(work, "relay"), "-listen", relayAddr, "-pools=", "-status-srv=")
	discoID := keyPair(t, filepath.Join(work, "disco"))
	discoAddr := freeAddr(t)
	startDaemon(t, filepath.Join(work, "disco.log"), discoBin,
		"--cert", filepath.Join(work, "disco", "cert.pem"), "--key", filepath.Join(work, "disco", "key.pem"),
		"--listen", discoAddr, "--db-dir", filepath.Join(work, "disco"))
	relayURI := fmt.Sprintf("relay://%s/?id=%s", relayAddr, relayID)
	discoURI := fmt.Sprintf("https://%s/?id=%s", discoAddr, discoID)

	viaInfra := func(listen []string) func(*config.Configuration, *config.FolderConfiguration) {
		return func(c *config.Configuration, _ *config.FolderConfiguration) {
			c.Options.RawListenAddresses = listen
			c.Options.RelaysEnabled = true
			c.Options.GlobalAnnEnabled = true
			c.Options.RawGlobalAnnServers = []string{discoURI}
			for i := range c.Devices {
				c.Devices[i].Addresses = []string{"dynamic"}
			}
		}
	}
	computer, phone := newNode(t, "computer"), newNode(t, "phone")
	data := randomData(77, 24<<20)
	computer.writeFile("show/e01.mkv", data)
	computer.configure(config.FolderTypeSendReceive, []share{{phone, ""}}, viaInfra([]string{relayURI}))
	phone.configure(config.FolderTypeReceiveOnly, []share{{computer, ""}}, func(c *config.Configuration, f *config.FolderConfiguration) {
		phonePrefs(c, f)
		// An empty list is saved as nothing and loads as "default", which
		// includes the public relay pool; a loopback listener means "dial out
		// only".
		viaInfra([]string{"tcp://" + phone.bepAddr})(c, f)
	})
	computer.startSubprocess()
	computer.scan()

	// Wait until our discovery server returns the computer's relay address,
	// so the phone's first lookup does not hit the negative cache.
	cl := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}, Timeout: 5 * time.Second}
	var announced []string
	waitFor(t, waitTimeout, "the computer announced through our discovery server", func() bool {
		resp, err := cl.Get(fmt.Sprintf("https://%s/?device=%s", discoAddr, computer.id))
		if err != nil {
			return false
		}
		defer resp.Body.Close()
		var ann struct {
			Addresses []string `json:"addresses"`
		}
		if json.NewDecoder(resp.Body).Decode(&ann) != nil {
			return false
		}
		announced = ann.Addresses
		return len(ann.Addresses) > 0
	})

	t0 := time.Now()
	startStarPhone(phone)
	waitFor(t, waitTimeout, "phone connected through the relay", func() bool { return phone.connectedTo(computer) })
	connectTime := time.Since(t0)
	var conns struct {
		Connections map[string]struct {
			Type    string `json:"type"`
			Address string `json:"address"`
		} `json:"connections"`
	}
	phone.get("/rest/system/connections", &conns)
	c := conns.Connections[computer.id.String()]

	in := phone.internals()
	waitFor(t, waitTimeout, "e01.mkv available", func() bool { return available(in, "show/e01.mkv") })
	pl := newPuller(in)
	dst := filepath.Join(t.TempDir(), "e01.mkv")
	t0 = time.Now()
	if _, err := pl.fetch(context.Background(), "show/e01.mkv", dst); err != nil {
		t.Fatal(err)
	}
	dl := time.Since(t0)
	if bs, _ := os.ReadFile(dst); string(bs) != string(data) {
		t.Error("downloaded content differs")
	}

	// Which servers each side is configured to use and has used.
	var endpoints []string
	for _, n := range []*node{computer, phone} {
		var st struct {
			ConnectionServiceStatus map[string]any `json:"connectionServiceStatus"`
			DiscoveryStatus         map[string]any `json:"discoveryStatus"`
		}
		n.get("/rest/system/status", &st)
		for k := range st.ConnectionServiceStatus {
			endpoints = append(endpoints, n.name+" listener "+k)
		}
		for k := range st.DiscoveryStatus {
			endpoints = append(endpoints, n.name+" discovery "+k)
		}
	}
	for _, e := range endpoints {
		if strings.Contains(e, "syncthing.net") || !(strings.Contains(e, relayAddr) || strings.Contains(e, discoAddr) || strings.Contains(e, "127.0.0.1")) {
			t.Errorf("unexpected endpoint: %s", e)
		}
	}
	relayLog, _ := os.ReadFile(filepath.Join(work, "relay.log"))
	if strings.Contains(string(relayLog), "syncthing.net") {
		t.Errorf("relay log mentions syncthing.net:\n%s", relayLog)
	}
	result(t, "announced %v; phone connected in %v, type %q address %s; 24 MiB through the relay in %v (%d requests); endpoints %v",
		announced, connectTime.Round(time.Millisecond), c.Type, c.Address, dl.Round(time.Millisecond), pl.requests.Load(), endpoints)
	if !strings.HasPrefix(c.Type, "relay") {
		t.Errorf("connection type %q, want relay", c.Type)
	}
}
