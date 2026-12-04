//go:build noassets

package bridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/protocol"
)

func TestPublicNetworkDefaults(t *testing.T) {
	for _, raw := range []string{"", "{}"} {
		t.Run(fmt.Sprintf("%q", raw), func(t *testing.T) {
			checkPublicNetworkDefaults(t, raw)
		})
	}
}

func checkPublicNetworkDefaults(t *testing.T, raw string) {
	t.Helper()
	opts := config.New(protocol.EmptyDeviceID).Options
	opts.NATEnabled = false
	opts.StunKeepaliveStartS, opts.StunKeepaliveMinS = 0, 0
	n, err := parseNetwork(raw)
	if err != nil {
		t.Fatal(err)
	}
	n.apply(&opts)
	addresses := opts.ListenAddresses()
	if !opts.GlobalAnnEnabled || !opts.RelaysEnabled || opts.IsStunDisabled() ||
		!slices.Equal(opts.RawGlobalAnnServers, []string{"default"}) ||
		!slices.Equal(opts.RawStunServers, []string{"default"}) {
		t.Fatalf("public servers: discovery %v, relay enabled %v, STUN %v", opts.RawGlobalAnnServers, opts.RelaysEnabled, opts.RawStunServers)
	}
	for _, addr := range config.DefaultListenAddresses {
		if !slices.Contains(addresses, addr) {
			t.Fatalf("default listener %s missing from %v", addr, addresses)
		}
	}
}

// A start from the stock saved options must contact only the configured
// loopback endpoints. Observe service traffic and reject every DNS lookup.
func TestCustomNetworkAndDisabledServers(t *testing.T) {
	var discovery, relay atomic.Int64
	httpServer := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/discovery" && r.Method == http.MethodPost:
			discovery.Add(1)
			w.WriteHeader(http.StatusNoContent)
		default:
			http.NotFound(w, r)
		}
	}))
	defer httpServer.Close()

	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	var dns atomic.Int64
	previous := net.DefaultResolver
	net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: func(context.Context, string, string) (net.Conn, error) {
		dns.Add(1)
		return nil, errors.New("the custom network must not need DNS")
	}}
	defer func() { net.DefaultResolver = previous }()
	defer Stop()

	home := t.TempDir()
	listeners := []string{"tcp://127.0.0.1:0", "quic://127.0.0.1:0"}
	// The dynamic relay service uses the regular HTTPS client. Use a local
	// HTTP pool while discovery uses its own client with the test certificate.
	pool := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		relay.Add(1)
		fmt.Fprintln(w, `{"relays":[]}`)
	}))
	defer pool.Close()
	n := networkOptions{
		ListenAddresses:  listeners,
		DiscoveryServers: []string{httpServer.URL + "/discovery?insecure"},
		RelayServers:     []string{"dynamic+" + pool.URL},
		STUNServers:      []string{udp.LocalAddr().String()},
	}
	input, err := json.Marshal(n)
	if err != nil {
		t.Fatal(err)
	}
	if err := Start(home, string(input)); err != nil {
		t.Fatal(err)
	}

	if err := udp.SetReadDeadline(time.Now().Add(10 * time.Second)); err != nil {
		t.Fatal(err)
	}
	var packet [2048]byte
	if count, _, err := udp.ReadFrom(packet[:]); err != nil || count < 20 {
		t.Fatalf("expected a STUN request at the custom address: %d bytes, %v", count, err)
	}
	deadline := time.Now().Add(10 * time.Second)
	for discovery.Load() == 0 || relay.Load() == 0 {
		if time.Now().After(deadline) {
			t.Fatalf("custom service requests: discovery %d, relay %d", discovery.Load(), relay.Load())
		}
		time.Sleep(25 * time.Millisecond)
	}

	var opts config.OptionsConfiguration
	get(t, APIAddress(), APIKey(), "/rest/config/options", &opts)
	if !slices.Equal(opts.RawListenAddresses, append(slices.Clone(listeners), n.RelayServers...)) ||
		!slices.Equal(opts.GlobalDiscoveryServers(), n.DiscoveryServers) ||
		!slices.Equal(opts.RawStunServers, n.STUNServers) {
		t.Fatalf("custom addresses changed at start: %v, %v, %v", opts.RawListenAddresses, opts.RawGlobalAnnServers, opts.RawStunServers)
	}
	if err := Stop(); err != nil {
		t.Fatal(err)
	}

	// Start again from the custom saved options, this time explicitly off.
	disabled := `{"listenAddresses":[],"discoveryServers":[],"relayServers":[],"stunServers":[]}`
	discoveryBefore, relayBefore := discovery.Load(), relay.Load()
	if err := Start(home, disabled); err != nil {
		t.Fatal(err)
	}
	get(t, APIAddress(), APIKey(), "/rest/config/options", &opts)
	if opts.GlobalAnnEnabled || opts.RelaysEnabled || !opts.IsStunDisabled() {
		t.Fatalf("settings from the previous start survived: discovery=%v relays=%v STUN disabled=%v",
			opts.GlobalAnnEnabled, opts.RelaysEnabled, opts.IsStunDisabled())
	}
	for _, addrs := range [][]string{opts.RawListenAddresses, opts.RawGlobalAnnServers, opts.RawStunServers} {
		if !slices.Equal(addrs, []string{""}) {
			t.Fatalf("disabled addresses: %q", addrs)
		}
	}
	if err := Stop(); err != nil {
		t.Fatal(err)
	}
	if discovery.Load() != discoveryBefore || relay.Load() != relayBefore {
		t.Fatal("disabled start contacted a custom server from the previous start")
	}
	if count := dns.Load(); count != 0 {
		t.Fatalf("custom or disabled settings attempted %d DNS requests", count)
	}
}

func TestRejectInvalidNetworkOptions(t *testing.T) {
	for _, raw := range []string{
		`null`,
		`[]`,
		`{"disocveryServers":[]}`,
		`{"listenAddresses":null}`,
		`{"discoveryServers":null}`,
		`{"relayServers":null}`,
		`{"relayServers":null,"relayServers":[]}`,
		`{"stunServers":null}`,
		`{"stunServers":[null]}`,
		`{"listenAddresses":["default"],"relayServers":[]}`,
	} {
		if _, err := parseNetwork(raw); err == nil {
			t.Fatalf("%s: accepted invalid network options", raw)
		}
	}
}

func TestExplicitServerMayUsePublicDomain(t *testing.T) {
	const relay = "dynamic+https://relays.syncthing.net/endpoint"
	n, err := parseNetwork(`{"relayServers":["` + relay + `"]}`)
	if err != nil {
		t.Fatal(err)
	}
	opts := config.New(protocol.EmptyDeviceID).Options
	n.apply(&opts)
	if !opts.RelaysEnabled || !slices.Contains(opts.RawListenAddresses, relay) || opts.GlobalAnnEnabled || !opts.IsStunDisabled() {
		t.Fatalf("explicit relay settings unexpectedly enabled discovery or STUN: %v", opts.RawListenAddresses)
	}
}
