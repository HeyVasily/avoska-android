//go:build noassets

package engine

import (
	"fmt"
	"io"
	"net"
	"os"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// What the pinned Syncthing does with its open connections when an option the
// app restarts it for changes while it runs.

func diagnostic(t *testing.T) {
	t.Helper()
	if os.Getenv("ENGINE_DIAGNOSTICS") != "1" {
		t.Skip("diagnostic: set ENGINE_DIAGNOSTICS=1")
	}
}

func (n *node) patchOptions(fields map[string]any) {
	n.t.Helper()
	if err := n.do("PATCH", "/rest/config/options", fields, nil); err != nil {
		n.t.Fatal(err)
	}
}

func (n *node) patchDevice(d *node, fields map[string]any) {
	n.t.Helper()
	if err := n.do("PATCH", "/rest/config/devices/"+d.id.String(), fields, nil); err != nil {
		n.t.Fatal(err)
	}
}

// established lists the start times of the connections to d: a connection that
// was replaced has another one.
func (n *node) established(d *node) []string {
	n.t.Helper()
	type info struct {
		StartedAt string `json:"startedAt"`
		Address   string `json:"address"`
		Type      string `json:"type"`
	}
	var resp struct {
		Connections map[string]struct {
			Connected bool   `json:"connected"`
			Primary   info   `json:"primary"`
			Secondary []info `json:"secondary"`
		} `json:"connections"`
	}
	n.get("/rest/system/connections", &resp)
	c := resp.Connections[d.id.String()]
	if !c.Connected {
		return nil
	}
	var all []string
	for _, i := range append([]info{c.Primary}, c.Secondary...) {
		all = append(all, fmt.Sprintf("%s %s %s", i.Type, i.Address, i.StartedAt))
	}
	return all
}

// atWork: one connection to d, which the model has started.
func (n *node) atWork(d *node) bool {
	links := n.established(d)
	return len(links) == 1 && !strings.HasSuffix(links[0], " 0001-01-01T00:00:00Z")
}

// optionPair: one connection between a bridge phone and a computer that both
// listen on listen; the phone dials unless computerDials.
func optionPair(t *testing.T, relay, scheme string, computerDials bool) *pair {
	t.Helper()
	address := func(n *node) string {
		if scheme == "relay" {
			return relay
		}
		return scheme + "://" + n.bepAddr
	}
	listen := func(n *node) []string { return slices.Compact([]string{address(n), "tcp://" + n.bepAddr}) }
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	configure := func(n, d *node, dials bool) {
		c := n.baseConfig(d)
		c.Options.RawListenAddresses = listen(n)
		c.Options.RelaysEnabled = scheme == "relay"
		c.Options.ReconnectIntervalS = 5
		setAddresses(&c, d, []string{"dynamic"})
		if dials {
			setAddresses(&c, d, []string{address(d)})
		}
		for i := range c.Devices {
			c.Devices[i].RawNumConnections = 1
		}
		n.writeConfig(c)
	}
	configure(p.phone, p.peer, !computerDials)
	configure(p.peer, p.phone, computerDials)
	p.peer.startSubprocess()
	p.phone.startInProcess()
	waitFor(t, waitTimeout, "a connection at work", func() bool { return p.phone.atWork(p.peer) })
	return p
}

// TestLiveOptionsAndOpenConnections changes one option of the phone and looks
// whether the open connection survives.
func TestLiveOptionsAndOpenConnections(t *testing.T) {
	diagnostic(t)
	relay := startRelay(t)
	for _, c := range []struct {
		name          string
		scheme        string
		computerDials bool
		change        func(p *pair)
	}{
		{"allowedNetworks without the computer", "tcp", false, func(p *pair) {
			p.phone.patchDevice(p.peer, map[string]any{"allowedNetworks": []string{"127.0.0.2/32"}})
		}},
		{"TCP listener removed, TCP link dialed", "tcp", false, func(p *pair) {
			p.phone.patchOptions(map[string]any{"listenAddresses": []string{""}})
		}},
		{"TCP listener removed, TCP link accepted", "tcp", true, func(p *pair) {
			p.phone.patchOptions(map[string]any{"listenAddresses": []string{""}})
		}},
		{"QUIC listener removed, QUIC link dialed", "quic", false, func(p *pair) {
			p.phone.patchOptions(map[string]any{"listenAddresses": []string{"tcp://" + p.phone.bepAddr}})
		}},
		{"QUIC listener removed, QUIC link accepted", "quic", true, func(p *pair) {
			p.phone.patchOptions(map[string]any{"listenAddresses": []string{"tcp://" + p.phone.bepAddr}})
		}},
		{"relays off, relay link dialed", "relay", false, func(p *pair) {
			p.phone.patchOptions(map[string]any{"relaysEnabled": false, "listenAddresses": []string{"tcp://" + p.phone.bepAddr}})
		}},
		{"relays off, relay link accepted", "relay", true, func(p *pair) {
			p.phone.patchOptions(map[string]any{"relaysEnabled": false, "listenAddresses": []string{"tcp://" + p.phone.bepAddr}})
		}},
		{"discovery, NAT and STUN changed", "tcp", false, func(p *pair) {
			p.phone.patchOptions(map[string]any{"globalAnnounceEnabled": true, "natEnabled": true,
				"globalAnnounceServers": []string{"https://127.0.0.1:1/?insecure"}, "stunServers": []string{"127.0.0.1:1"}})
			waitFor(t, waitTimeout, "the new discovery server is in use", func() bool {
				var s struct {
					DiscoveryStatus map[string]any `json:"discoveryStatus"`
				}
				p.phone.get("/rest/system/status", &s)
				for name := range s.DiscoveryStatus {
					if strings.Contains(name, "127.0.0.1:1") {
						return true
					}
				}
				return false
			})
		}},
		{"device paused and resumed", "tcp", false, func(p *pair) {
			t0 := time.Now()
			p.phone.patchDevice(p.peer, map[string]any{"paused": true})
			waitFor(t, waitTimeout, "disconnected", func() bool { return len(p.phone.established(p.peer)) == 0 })
			closed := time.Since(t0)
			p.phone.patchDevice(p.peer, map[string]any{"paused": false})
			waitFor(t, waitTimeout, "connected again", func() bool { return p.phone.atWork(p.peer) })
			result(t, "closed after %v, at work again after %v", closed.Round(time.Millisecond), time.Since(t0).Round(time.Millisecond))
		}},
	} {
		t.Run(c.name, func(t *testing.T) {
			p := optionPair(t, relay.uri, c.scheme, c.computerDials)
			before := p.phone.established(p.peer)
			c.change(p)
			time.Sleep(3 * time.Second)
			after := p.phone.established(p.peer)
			var required struct {
				RequiresRestart bool `json:"requiresRestart"`
			}
			p.phone.get("/rest/config/restart-required", &required)
			result(t, "%v -> %v; the same connection: %v; Syncthing asks for a restart: %v", before, after, slices.Equal(before, after), required.RequiresRestart)
		})
	}
}

// helloHold is a proxy that holds what the server sends once the client has
// finished its TLS handshake: both sides then wait for the other's Hello.
type helloHold struct {
	addr    string
	held    chan struct{}
	release chan struct{}
}

func startHelloHold(t *testing.T, target func() string) *helloHold {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	h := &helloHold{addr: ln.Addr().String(), held: make(chan struct{}), release: make(chan struct{})}
	go func() {
		client, err := ln.Accept() // one connection only
		if err != nil {
			return
		}
		server, err := net.Dial("tcp4", target())
		if err != nil {
			client.Close()
			return
		}
		var hold atomic.Bool
		go func() {
			defer client.Close()
			buf := make([]byte, 32<<10)
			for {
				n, err := server.Read(buf)
				if hold.Load() {
					<-h.release
				}
				if n > 0 {
					_, _ = client.Write(buf[:n])
				}
				if err != nil {
					return
				}
			}
		}()
		defer server.Close()
		buf := make([]byte, 32<<10)
		n, err := client.Read(buf) // ClientHello
		if err != nil {
			return
		}
		_, _ = server.Write(buf[:n])
		if n, err = client.Read(buf); err != nil { // Finished
			return
		}
		hold.Store(true)
		_, _ = server.Write(buf[:n])
		close(h.held)
		_, _ = io.Copy(server, client)
	}()
	return h
}

// TestLivePauseMissesAConnectionInItsHello: a device pause closes the
// connections the model knows. One that passed the network check and waits for
// the computer's Hello is not among them, and nothing checks it again.
func TestLivePauseMissesAConnectionInItsHello(t *testing.T) {
	diagnostic(t)
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	h := startHelloHold(t, func() string { return p.peer.bepAddr })
	pc := p.peer.baseConfig(p.phone)
	setAddresses(&pc, p.phone, []string{"dynamic"})
	p.peer.writeConfig(pc)
	fc := p.phone.baseConfig(p.peer)
	fc.Options.RawListenAddresses = []string{""}
	setAddresses(&fc, p.peer, []string{"tcp://" + h.addr})
	p.phone.writeConfig(fc)
	p.peer.startSubprocess()
	p.phone.startInProcess()
	select {
	case <-h.held:
	case <-time.After(waitTimeout):
		t.Fatal("the phone did not dial")
	}
	time.Sleep(500 * time.Millisecond)
	p.phone.patchDevice(p.peer, map[string]any{"paused": true})
	p.phone.patchDevice(p.peer, map[string]any{"allowedNetworks": []string{"127.0.0.2/32"}})
	close(h.release)
	time.Sleep(2 * time.Second)
	result(t, "connections while paused with the computer's network not allowed: %v", p.phone.established(p.peer))
	p.phone.patchDevice(p.peer, map[string]any{"paused": false})
	time.Sleep(2 * time.Second)
	result(t, "connections after the resume with the computer's network not allowed: %v", p.phone.established(p.peer))
}

// TestLiveWidening: a session that allowed only another network and no relay
// becomes a normal one while it runs. An open connection that was allowed
// stays; a computer that was not dialed waits for a redial unless the device
// is paused and resumed, as the bridge's DialNow does.
func TestLiveWidening(t *testing.T) {
	diagnostic(t)
	for _, dialNow := range []bool{false, true} {
		t.Run(fmt.Sprintf("dial now %v", dialNow), func(t *testing.T) {
			p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
			pc := p.peer.baseConfig(p.phone)
			setAddresses(&pc, p.phone, []string{"dynamic"})
			p.peer.writeConfig(pc)
			fc := p.phone.baseConfig(p.peer)
			for i := range fc.Devices {
				fc.Devices[i].AllowedNetworks = []string{"127.0.0.2/32"}
			}
			p.phone.writeConfig(fc)
			p.peer.startSubprocess()
			p.phone.startInProcess()
			time.Sleep(12 * time.Second)
			if links := p.phone.established(p.peer); len(links) > 0 {
				t.Fatalf("connected over a network that is not allowed: %v", links)
			}
			t0 := time.Now()
			p.phone.patchDevice(p.peer, map[string]any{"allowedNetworks": []string{}})
			if dialNow {
				p.phone.patchDevice(p.peer, map[string]any{"paused": true})
				p.phone.patchDevice(p.peer, map[string]any{"paused": false})
			}
			waitFor(t, waitTimeout, "connection", func() bool { return p.phone.atWork(p.peer) })
			result(t, "at work %v after the network was allowed", time.Since(t0).Round(100*time.Millisecond))
		})
	}
}

// TestLiveWideningReachesARelay: relays and QUIC, off when the session
// started, are turned on while it runs. The computer answers at a relay only.
func TestLiveWideningReachesARelay(t *testing.T) {
	diagnostic(t)
	relay := startRelay(t)
	p := &pair{phone: newNode(t, "phone"), peer: newNode(t, "computer")}
	pc := p.peer.baseConfig(p.phone)
	pc.Options.RawListenAddresses = []string{relay.uri}
	pc.Options.RelaysEnabled = true
	setAddresses(&pc, p.phone, []string{"dynamic"})
	p.peer.writeConfig(pc)
	fc := p.phone.baseConfig(p.peer)
	fc.Options.RawListenAddresses = []string{"tcp://" + p.phone.bepAddr}
	fc.Options.RelaysEnabled = false
	setAddresses(&fc, p.peer, []string{relay.uri})
	for i := range fc.Devices {
		fc.Devices[i].AllowedNetworks = []string{"127.0.0.2/32"}
	}
	p.phone.writeConfig(fc)
	p.peer.startSubprocess()
	p.phone.startInProcess()
	time.Sleep(12 * time.Second)
	if links := p.phone.established(p.peer); len(links) > 0 {
		t.Fatalf("connected with relays off: %v", links)
	}
	listeners := func() int {
		var s struct {
			Status map[string]struct {
				Error *string `json:"error"`
			} `json:"connectionServiceStatus"`
		}
		p.phone.get("/rest/system/status", &s)
		working := 0
		for _, l := range s.Status {
			if l.Error == nil {
				working++
			}
		}
		return working
	}
	before := listeners()
	t0 := time.Now()
	p.phone.patchOptions(map[string]any{"relaysEnabled": true,
		"listenAddresses": []string{"tcp://" + p.phone.bepAddr, "quic://" + p.phone.bepAddr, relay.uri}})
	p.phone.patchDevice(p.peer, map[string]any{"allowedNetworks": []string{}, "paused": true})
	p.phone.patchDevice(p.peer, map[string]any{"paused": false})
	waitFor(t, waitTimeout, "connection", func() bool { return len(p.phone.established(p.peer)) > 0 })
	connected := time.Since(t0).Round(100 * time.Millisecond)
	waitFor(t, waitTimeout, "three listeners", func() bool { return listeners() == 3 })
	result(t, "connected %v after the change: %v; working listeners %d -> 3", connected, p.phone.established(p.peer), before)
}
