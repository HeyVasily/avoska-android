//go:build noassets

package engine

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
)

// The dead link of dead_link_test.go with the kernel's own timeouts: the phone
// and the computer are in two network namespaces joined by a Wi-Fi (local for
// both) and mobile data (local for neither), and the phone loses one of them.

const (
	wifiPhone, wifiComputer     = "192.168.7.2", "192.168.7.1"
	mobilePhone, mobileComputer = "10.55.0.2", "10.9.0.1"
)

type twoNetworks struct {
	t      *testing.T
	holder *exec.Cmd
}

func command(t *testing.T, line string) {
	t.Helper()
	args := strings.Fields(line)
	if out, err := exec.Command(args[0], args[1:]...).CombinedOutput(); err != nil {
		t.Fatalf("%s: %v: %s", line, err, out)
	}
}

func (n *twoNetworks) inComputer(line string) {
	n.t.Helper()
	command(n.t, fmt.Sprintf("nsenter -t %d -n %s", n.holder.Process.Pid, line))
}

func startTwoNetworks(t *testing.T) *twoNetworks {
	t.Helper()
	holder := exec.Command("unshare", "-n", "sleep", "infinity")
	holder.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	if err := holder.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = holder.Process.Kill(); _ = holder.Wait() })
	n := &twoNetworks{t: t, holder: holder}
	own, _ := os.Readlink("/proc/self/ns/net")
	waitFor(t, waitTimeout, "the computer's network namespace", func() bool {
		other, err := os.Readlink(fmt.Sprintf("/proc/%d/ns/net", holder.Process.Pid))
		return err == nil && other != own
	})
	pid := strconv.Itoa(holder.Process.Pid)
	command(t, "ip link add wifi type veth peer name wifi netns "+pid)
	command(t, "ip link add mobile type veth peer name mobile netns "+pid)
	n.inComputer("ip link set lo up")
	n.inComputer("ip addr add " + mobileComputer + "/32 dev lo")
	n.inComputer("ip addr add " + wifiComputer + "/24 dev wifi")
	n.inComputer("ip addr add 10.77.0.1/24 dev mobile")
	n.inComputer("ip link set wifi up")
	n.inComputer("ip link set mobile up")
	n.inComputer("ip route add " + mobilePhone + " via 10.77.0.2")
	command(t, "ip link set wifi up")
	command(t, "ip link set mobile up")
	command(t, "ip addr add 10.77.0.2/24 dev mobile")
	return n
}

// join and leave give and take the phone's address on a network. The packets
// of a left network's sockets have nowhere to go, and Android destroys the
// sockets; the computer hears nothing.
func (n *twoNetworks) join(network string) {
	if network == "wifi" {
		command(n.t, "ip addr add "+wifiPhone+"/24 dev wifi")
	} else {
		command(n.t, "ip addr add "+mobilePhone+"/32 dev mobile")
		command(n.t, "ip route add "+mobileComputer+" via 10.77.0.1 src "+mobilePhone)
	}
}

func (n *twoNetworks) leave(network string) {
	address := wifiPhone
	if network == "wifi" {
		command(n.t, "ip addr del "+wifiPhone+"/24 dev wifi")
	} else {
		address = mobilePhone
		command(n.t, "ip route del "+mobileComputer)
		command(n.t, "ip addr del "+mobilePhone+"/32 dev mobile")
	}
	command(n.t, "ss -K src "+address)
}

func (n *twoNetworks) startComputer(c *node) {
	exe, err := os.Executable()
	if err != nil {
		n.t.Fatal(err)
	}
	log, err := os.Create(filepath.Join(c.home, "process.log"))
	if err != nil {
		n.t.Fatal(err)
	}
	cmd := exec.Command("nsenter", "-t", strconv.Itoa(n.holder.Process.Pid), "-n", exe, "-test.run=^$")
	cmd.Env = append(os.Environ(), helperHomeEnv+"="+c.home)
	cmd.Stdout, cmd.Stderr = log, log
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	if err := cmd.Start(); err != nil {
		n.t.Fatal(err)
	}
	c.cmd, c.exited = cmd, make(chan struct{})
	go func() { _ = cmd.Wait(); log.Close(); close(c.exited) }()
	c.waitAPI()
}

// startBridgeOn starts the bridge listening on every interface with schemes.
func (n *node) startBridgeOn(schemes []string) {
	n.t.Helper()
	var listen []string
	for _, scheme := range schemes {
		listen = append(listen, fmt.Sprintf("%q", scheme+"://0.0.0.0"+port(n.bepAddr)))
	}
	if err := bridge.Start(n.home, fmt.Sprintf(`{"listenAddresses":[%s],"discoveryServers":[]}`, strings.Join(listen, ",")), ""); err != nil {
		n.t.Fatal(err)
	}
	n.usingBridge = true
	n.apiAddr, n.apiKey = bridge.APIAddress(), bridge.APIKey()
	n.waitAPI()
}

func port(address string) string { return address[strings.LastIndex(address, ":"):] }

// TestDeadNetwork measures how long the phone gets no cluster configuration
// after it left a network, with the computer's real timeouts.
func TestDeadNetwork(t *testing.T) {
	diagnostic(t)
	if os.Geteuid() != 0 {
		t.Skip("needs its own network namespace; run through dev/test-engine.sh")
	}
	for _, c := range []struct {
		name    string
		from    string
		scheme  string
		restart bool
		// prefer: the phone ranks QUIC above TCP and listens on these schemes;
		// the computer is a stock one with both and dials the phone over both.
		prefer []string
		then   func(n *twoNetworks)
	}{
		{"Wi-Fi to mobile data", "wifi", "tcp", false, nil, func(n *twoNetworks) { n.join("mobile") }},
		{"Wi-Fi to mobile data with one restart", "wifi", "tcp", true, nil, func(n *twoNetworks) { n.join("mobile") }},
		{"Wi-Fi to mobile data over QUIC", "wifi", "quic", false, nil, func(n *twoNetworks) { n.join("mobile") }},
		{"Wi-Fi to mobile data, the phone prefers QUIC", "wifi", "quic", false, []string{"quic"}, func(n *twoNetworks) { n.join("mobile") }},
		{"Wi-Fi to mobile data, the phone prefers QUIC and listens on TCP", "wifi", "quic", false, []string{"quic", "tcp"}, func(n *twoNetworks) { n.join("mobile") }},
		{"mobile data to Wi-Fi", "mobile", "tcp", false, nil, func(n *twoNetworks) { n.join("wifi") }},
		{"Wi-Fi back on the same address after 10 s", "wifi", "tcp", false, nil, func(n *twoNetworks) {
			time.Sleep(10 * time.Second)
			n.join("wifi")
		}},
	} {
		t.Run(c.name, func(t *testing.T) {
			n := startTwoNetworks(t)
			n.join(c.from)
			p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
			p.peer.writeFile("a.bin", randomData(7, 300_000))
			p.peer.apiAddr = "10.77.0.1" + port(p.peer.apiAddr)
			p.peer.bepAddr = "0.0.0.0" + port(p.peer.bepAddr)
			pc := p.peer.baseConfig(p.phone)
			pc.Options.RawListenAddresses = []string{c.scheme + "://" + p.peer.bepAddr}
			if c.prefer != nil {
				pc.Options.RawListenAddresses = append(pc.Options.RawListenAddresses, "tcp://"+p.peer.bepAddr)
			}
			setAddresses(&pc, p.phone, []string{"dynamic"})
			if c.prefer != nil {
				setAddresses(&pc, p.phone, []string{"tcp://" + wifiPhone + port(p.phone.bepAddr), "quic://" + wifiPhone + port(p.phone.bepAddr)})
				pc.Options.ReconnectIntervalS = 10
			}
			p.peer.folderConfig(&pc, config.FolderTypeSendReceive, p.phone)
			p.peer.writeConfig(pc)
			fc := p.phone.baseConfig(p.peer)
			fc.Options.ReconnectIntervalS = 20
			setAddresses(&fc, p.peer, []string{c.scheme + "://" + wifiComputer + port(p.peer.bepAddr), c.scheme + "://" + mobileComputer + port(p.peer.bepAddr)})
			if c.prefer != nil {
				setAddresses(&fc, p.peer, []string{
					"tcp://" + wifiComputer + port(p.peer.bepAddr), "quic://" + wifiComputer + port(p.peer.bepAddr),
					"tcp://" + mobileComputer + port(p.peer.bepAddr), "quic://" + mobileComputer + port(p.peer.bepAddr)})
				fc.Options.ConnectionPriorityQUICLAN, fc.Options.ConnectionPriorityTCPLAN = 10, 20
				fc.Options.ConnectionPriorityQUICWAN, fc.Options.ConnectionPriorityTCPWAN = 30, 40
			}
			p.phone.folderConfig(&fc, config.FolderTypeReceiveOnly, p.peer).Paused = true
			p.phone.writeConfig(fc)
			n.startComputer(p.peer)
			traceConnections(t, p.peer)
			p.peer.scan()
			if c.prefer == nil {
				p.phone.startBridge()
			} else {
				p.phone.startBridgeOn(c.prefer)
			}
			p.phone.setIgnoreAll()
			p.phone.patchFolder(map[string]any{"paused": false})
			p.waitIndex()
			waitFor(t, waitTimeout, "three connections", func() bool { return len(p.peer.connectionsTo(p.phone).all()) == 3 })

			if c.prefer != nil {
				var changes, count int
				last := ""
				for range 300 {
					time.Sleep(200 * time.Millisecond)
					now := fmt.Sprint(p.phone.established(p.peer))
					if now != last {
						changes++
					}
					last = now
					count = len(p.phone.established(p.peer))
				}
				result(t, "in 60 s the links changed %d times; now %d: %v", changes, count, last)
			}
			before := p.phone.clusterConfigs()
			t0 := time.Now()
			since := func() time.Duration { return time.Since(t0).Round(100 * time.Millisecond) }
			n.leave(c.from)
			c.then(n)
			if c.restart {
				p.restartBridge(0)
				before = 0
			}
			gone := c.restart
			var connected, configured time.Duration
			for since() < 12*time.Minute && configured == 0 {
				time.Sleep(100 * time.Millisecond)
				if now := p.phone.connectedTo(p.peer); !now {
					gone = true
				} else if gone && connected == 0 {
					connected = since()
				}
				if p.phone.clusterConfigs() > before {
					configured = since()
				}
			}
			result(t, "links at the end: %v", p.phone.established(p.peer))
			result(t, "connected again after %v, cluster configuration after %v (0: not in 12 minutes)", connected, configured)
		})
	}
}
