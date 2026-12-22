//go:build noassets

package engine

import (
	"context"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/HeyVasily/avoska-android/engine/bridge"
	"github.com/syncthing/syncthing/lib/config"
)

// A network that goes away takes the phone's connections with it, and nothing
// tells the computer: no FIN and no RST arrives. The computer keeps such a dead
// link until its own timeout. These tests reproduce that with a proxy and show
// what the phone gets meanwhile. They describe the pinned Syncthing, whose
// computer side the app cannot change.

// linkProxy forwards TCP connections to a target. lose makes the present ones
// dead: the phone's sockets are destroyed, as Android does when their network
// goes away, while the computer's stay open and silent. Later ones work.
type linkProxy struct {
	addr   string
	target atomic.Pointer[string]

	mu    sync.Mutex
	links []*link
}

type link struct {
	phone, computer net.Conn
	dead            atomic.Bool
	ended           atomic.Bool // the computer closed its end
}

func startLinkProxy(t *testing.T) *linkProxy {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	p := &linkProxy{addr: ln.Addr().String()}
	go func() {
		for {
			phone, err := ln.Accept()
			if err != nil {
				return
			}
			computer, err := net.Dial("tcp4", *p.target.Load())
			if err != nil {
				phone.Close()
				continue
			}
			l := &link{phone: phone, computer: computer}
			p.mu.Lock()
			p.links = append(p.links, l)
			p.mu.Unlock()
			go l.pump(computer, phone)
			go l.pump(phone, computer)
		}
	}()
	t.Cleanup(func() {
		ln.Close()
		p.mu.Lock()
		defer p.mu.Unlock()
		for _, l := range p.links {
			l.phone.Close()
			l.computer.Close()
		}
	})
	return p
}

// pump copies until an end closes. A dead link drops what it reads and passes
// no close on.
func (l *link) pump(to, from net.Conn) {
	buf := make([]byte, 32<<10)
	for {
		n, err := from.Read(buf)
		dead := l.dead.Load()
		if n > 0 && !dead {
			_, _ = to.Write(buf[:n])
		}
		if err != nil {
			from.Close()
			if !dead {
				to.Close()
			}
			if from == l.computer {
				l.ended.Store(true)
			}
			return
		}
	}
}

// lose makes the oldest links dead, up to limit (0: all), and closes the rest
// properly. It returns how many are dead.
func (p *linkProxy) lose(limit int) int {
	p.mu.Lock()
	defer p.mu.Unlock()
	n := 0
	for _, l := range p.links {
		if l.ended.Load() || l.dead.Load() {
			continue
		}
		if limit > 0 && n == limit {
			l.phone.Close()
			continue
		}
		l.dead.Store(true)
		_ = l.phone.(*net.TCPConn).SetLinger(0)
		l.phone.Close()
		n++
	}
	return n
}

// held is how many dead links the computer still has open.
func (p *linkProxy) held() int {
	p.mu.Lock()
	defer p.mu.Unlock()
	n := 0
	for _, l := range p.links {
		if l.dead.Load() && !l.ended.Load() {
			n++
		}
	}
	return n
}

func (n *node) clusterConfigs() int {
	var evs []event
	if err := n.do("GET", "/rest/events?since=0&timeout=0", nil, &evs); err != nil {
		return 0
	}
	count := 0
	for _, e := range evs {
		if e.Type == "ClusterConfigReceived" {
			count++
		}
	}
	return count
}

func deadLinkPair(t *testing.T, proxy *linkProxy, phoneBridge bool, links int, files map[string][]byte) *pair {
	t.Helper()
	p := newPair(t, pairOpts{
		files: files, phoneBridge: phoneBridge,
		peerCfg: func(c *config.Configuration, _ *config.FolderConfiguration) {
			// The computer cannot dial the phone, as behind mobile data.
			c.Devices[1].Addresses = []string{"dynamic"}
			for i := range c.Devices {
				c.Devices[i].RawNumConnections = links
			}
		},
		phoneCfg: func(c *config.Configuration, _ *config.FolderConfiguration) {
			for i := range c.Devices {
				c.Devices[i].RawNumConnections = links
				if len(c.Devices[i].Addresses) > 0 && strings.HasPrefix(c.Devices[i].Addresses[0], "tcp://") {
					target := strings.TrimPrefix(c.Devices[i].Addresses[0], "tcp://")
					proxy.target.Store(&target)
					c.Devices[i].Addresses = []string{"tcp://" + proxy.addr}
				}
			}
		},
	})
	traceConnections(t, p.peer)
	return p
}

var connectionLines = regexp.MustCompile(`(?i)promoting|secondary ClusterConfig|Handling ClusterConfig|Not accepting|Added connection|Removed connection|Skipping dial|Abandon|close connection|ping timeout|rejected`)

// traceConnections prints the computer's connection decisions at the end of the
// test under ENGINE_TRACE=1. Only Syncthing's own main reads STTRACE.
func traceConnections(t *testing.T, n *node) {
	if os.Getenv("ENGINE_TRACE") != "1" {
		return
	}
	levels := map[string]string{"connections": "DEBUG", "model": "DEBUG", "protocol": "DEBUG"}
	if err := n.do("POST", "/rest/system/loglevels", levels, nil); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		out, _ := os.ReadFile(filepath.Join(n.home, "process.log"))
		for line := range strings.Lines(string(out)) {
			if connectionLines.MatchString(line) {
				t.Log(strings.TrimSpace(line))
			}
		}
	})
}

func (p *pair) restartBridge(settle time.Duration) {
	p.phone.stop()
	time.Sleep(settle)
	p.phone.startBridge()
}

// TestDeadLink: how long the phone waits for the computer's cluster
// configuration after its network went away, by how many of its connections
// died and what the app does next.
func TestDeadLink(t *testing.T) {
	diagnostic(t)
	wait := time.Duration(envInt("ENGINE_DEAD_LINK_SECONDS", 40)) * time.Second
	none := func(*testing.T, *pair) {}
	restart := func(settle time.Duration) func(*testing.T, *pair) {
		return func(_ *testing.T, p *pair) { p.restartBridge(settle) }
	}
	burst := func(_ *testing.T, p *pair) {
		p.restartBridge(0)
		time.Sleep(1200 * time.Millisecond)
		p.restartBridge(0)
		time.Sleep(3500 * time.Millisecond)
		p.restartBridge(0)
	}
	const kept = -1
	for _, c := range []struct {
		name string
		// links is numConnections on both sides, 0 for the default of 3.
		links int
		// dead is how many links the network takes along: 0 all, kept none.
		dead int
		then func(t *testing.T, p *pair)
	}{
		{"network kept/three restarts", 0, kept, burst},
		{"all dead/no restart", 0, 0, none},
		{"all dead/dial now", 0, 0, func(t *testing.T, _ *pair) {
			if err := bridge.DialNow(); err != nil {
				t.Fatal(err)
			}
		}},
		{"all dead/one restart", 0, 0, restart(0)},
		{"all dead/one restart after 1.5 s", 0, 0, restart(1500 * time.Millisecond)},
		{"all dead/three restarts", 0, 0, burst},
		{"two dead/no restart", 0, 2, none},
		{"two dead/three restarts", 0, 2, burst},
		{"one dead/no restart", 0, 1, none},
		{"one dead/one restart after 1.5 s", 0, 1, restart(1500 * time.Millisecond)},
		{"one connection, dead/no restart", 1, 0, none},
	} {
		t.Run(c.name, func(t *testing.T) {
			proxy := startLinkProxy(t)
			p := deadLinkPair(t, proxy, true, c.links, map[string][]byte{"a.bin": randomData(7, 300_000)})
			if c.links == 0 {
				waitFor(t, waitTimeout, "three connections", func() bool { return len(p.peer.connectionsTo(p.phone).all()) == 3 })
			}
			before, session := p.phone.clusterConfigs(), p.phone.apiKey
			t0 := time.Now()
			dead := 0
			if c.dead != kept {
				dead = proxy.lose(c.dead)
			}
			c.then(t, p)
			if p.phone.apiKey != session {
				before = 0
			}
			connected, configured := time.Duration(0), time.Duration(0)
			// Without a restart the phone first notices the loss.
			gone := p.phone.apiKey != session || c.dead == kept
			for time.Since(t0) < wait && configured == 0 {
				time.Sleep(100 * time.Millisecond)
				if now := p.phone.connectedTo(p.peer); !now {
					gone = true
				} else if gone && connected == 0 {
					connected = time.Since(t0)
				}
				if p.phone.clusterConfigs() > before {
					configured = time.Since(t0)
				}
			}
			download := "none in 10 s"
			id := startDownload(t, p.phone.downloadTempDir(), "a.bin")
			for end := time.Now().Add(10 * time.Second); time.Now().Before(end); time.Sleep(100 * time.Millisecond) {
				if s := readProgress(t, id); s.State != "running" {
					download = s.State
					break
				}
			}
			after := func(d time.Duration) string {
				if d == 0 {
					return "never in " + wait.String()
				}
				return "after " + d.Round(100*time.Millisecond).String()
			}
			result(t, "dead %d, held by the computer %d; connected %s, cluster configuration %s; links: phone %d, computer %d; download of an indexed file: %s",
				dead, proxy.held(), after(connected), after(configured), len(p.phone.connectionsTo(p.peer).all()), len(p.peer.connectionsTo(p.phone).all()), download)
		})
	}
}

// TestDeadLinkBlockRequest: a phone the computer accepts beside dead links gets
// no cluster configuration, so Syncthing names the computer for no block, but
// the computer still answers a request for one.
func TestDeadLinkBlockRequest(t *testing.T) {
	diagnostic(t)
	proxy := startLinkProxy(t)
	p := deadLinkPair(t, proxy, false, 0, map[string][]byte{"a.bin": randomData(7, 100_000)})
	waitFor(t, waitTimeout, "three connections", func() bool { return len(p.peer.connectionsTo(p.phone).all()) == 3 })
	in := p.phone.emb.app.Internals
	file, ok, err := in.GlobalFileInfo(folderID, "a.bin")
	if err != nil || !ok {
		t.Fatal(ok, err)
	}
	session := p.phone.established(p.peer)
	proxy.lose(2)
	waitFor(t, waitTimeout, "a new connection", func() bool {
		now := p.phone.established(p.peer)
		return len(now) > 0 && now[0] != session[0] && !strings.HasSuffix(now[0], " 0001-01-01T00:00:00Z")
	})
	time.Sleep(2 * time.Second)
	available, err := in.BlockAvailability(folderID, file, file.Blocks[0])
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	data, err := in.DownloadBlock(ctx, p.peer.id, folderID, "a.bin", 0, file.Blocks[0], false)
	result(t, "computers Syncthing names for the block: %d; a direct request returned %d bytes, error %v", len(available), len(data), err)
}
