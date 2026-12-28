//go:build noassets

package engine

import (
	"testing"
	"time"
)

// TestRestartBurstThroughTheBridgeIntoLocalOnly is the end-to-end test's
// burst of three sessions in six seconds as the app ran it: the phone in the
// bridge reaches the computer through a proxy and knows a relay; two normal
// sessions start about a second apart, and a local-only one follows a few
// seconds after the second connected. The last session must get the
// computer's cluster configuration at once: on loopback Syncthing keeps up
// with such a burst.
func TestRestartBurstThroughTheBridgeIntoLocalOnly(t *testing.T) {
	relay := startRelay(t)
	proxy := startProxy(t, "127.0.0.1:0", 0)
	p := localOnlyPair(t, relay.uri, map[string][]byte{"a.bin": randomData(7, 1000)}, func(c *node) []string {
		proxy.setTarget(c.bepAddr)
		return []string{relay.uri, "tcp://" + proxy.addr}
	}, false)
	p.peer.scan()
	p.waitIndex()
	clusterConfig := func() bool {
		for _, e := range p.phone.events(0, time.Second) {
			if e.Type == "ClusterConfigReceived" {
				return true
			}
		}
		return false
	}
	rounds := envInt("ENGINE_BURSTS", 3)
	var waits []time.Duration
	for i := 0; i < rounds; i++ {
		p.phone.stop()
		startBridgePhone(t, p, relay.uri, false)
		time.Sleep(1200 * time.Millisecond)
		p.phone.stop()
		startBridgePhone(t, p, relay.uri, false)
		waitFor(t, waitTimeout, "connected", func() bool { return p.phone.connectedTo(p.peer) })
		time.Sleep(3500 * time.Millisecond)
		p.phone.stop()
		startBridgePhone(t, p, relay.uri, true)
		waits = append(waits, waitFor(t, 150*time.Second, "the computer's cluster configuration", clusterConfig))
	}
	result(t, "%d bursts into local-only; start to cluster configuration %s", rounds, stats(waits))
	for _, w := range waits {
		if w > 20*time.Second {
			t.Errorf("a local-only session after a restart burst waited %v for the cluster configuration", w)
		}
	}
}
