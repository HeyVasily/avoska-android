//go:build noassets

package bridge

import (
	"errors"
	"net"
	"os"
	"path/filepath"
	"slices"
	"testing"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/events"
	"github.com/syncthing/syncthing/lib/protocol"
	"github.com/syncthing/syncthing/lib/syncthing"
)

func TestLocalOnlyTurnsServersAndNATOff(t *testing.T) {
	n, err := parseNetwork(`{"listenAddresses":["tcp://127.0.0.1:0"],"discoveryServers":["https://disco.example:8443/"],` +
		`"relayServers":["relay://relay.example:22067"],"stunServers":["stun.example:3478"],"localOnly":true}`)
	if err != nil || !n.LocalOnly {
		t.Fatalf("parse: %+v %v", n, err)
	}
	o := config.New(protocol.EmptyDeviceID).Options
	n.apply(&o)
	if o.GlobalAnnEnabled || o.RelaysEnabled || !o.IsStunDisabled() || o.NATEnabled || !o.LocalAnnEnabled ||
		!slices.Equal(o.ListenAddresses(), []string{"tcp://127.0.0.1:0"}) {
		t.Fatalf("local-only options: discovery %v relays %v stun %v nat %v local %v listen %v",
			o.GlobalAnnEnabled, o.RelaysEnabled, o.RawStunServers, o.NATEnabled, o.LocalAnnEnabled, o.ListenAddresses())
	}
	n.LocalOnly = false
	n.apply(&o)
	if !o.NATEnabled || !o.RelaysEnabled || !o.GlobalAnnEnabled {
		t.Fatalf("normal options after local-only: nat %v relays %v discovery %v", o.NATEnabled, o.RelaysEnabled, o.GlobalAnnEnabled)
	}
}

// localOnlyHome writes a config with two remote devices.
func localOnlyHome(t *testing.T) (home string, myID protocol.DeviceID, remotes []protocol.DeviceID) {
	t.Helper()
	home = t.TempDir()
	cert, err := syncthing.GenerateCertificate(filepath.Join(home, "cert.pem"), filepath.Join(home, "key.pem"))
	if err != nil {
		t.Fatal(err)
	}
	myID = protocol.NewDeviceID(cert.Certificate[0])
	cfg := config.New(myID)
	cfg.Options.LocalAnnEnabled = false
	for i := range 2 {
		id := protocol.NewDeviceID([]byte{byte(i + 1)})
		cfg.SetDevice(config.DeviceConfiguration{DeviceID: id, Addresses: []string{"dynamic"}})
		remotes = append(remotes, id)
	}
	if err := config.Wrap(filepath.Join(home, "config.xml"), cfg, myID, events.NoopLogger).Save(); err != nil {
		t.Fatal(err)
	}
	return home, myID, remotes
}

func TestLocalOnlyStartRestrictsEveryDeviceUntilANormalStart(t *testing.T) {
	home, myID, remotes := localOnlyHome(t)
	t.Cleanup(func() { _ = Stop(); _ = SetLocalNetworksForTest("") })
	want := []string{"10.9.0.0/16", "fd00:9::/64"}
	if err := SetLocalNetworksForTest(`["10.9.0.0/16","fd00:9::/64"]`); err != nil {
		t.Fatal(err)
	}
	const localOnly = `{"listenAddresses":["tcp://127.0.0.1:0"],"localOnly":true}`
	if err := Start(home, localOnly, ""); err != nil {
		t.Fatal(err)
	}
	cfg := instance.cfg.RawCopy()
	for _, id := range remotes {
		device, _, ok := cfg.Device(id)
		if !ok || !slices.Equal(device.AllowedNetworks, want) {
			t.Fatalf("device %v allowed networks %v", id, device.AllowedNetworks)
		}
		if !instance.downloads.devices[id] {
			t.Fatalf("device %v is not a provider of the local-only session", id)
		}
	}
	if self, _, _ := cfg.Device(myID); len(self.AllowedNetworks) != 0 {
		t.Fatalf("own device restricted: %v", self.AllowedNetworks)
	}
	if !slices.Equal(cfg.Defaults.Device.AllowedNetworks, want) || cfg.Options.RelaysEnabled || cfg.Options.GlobalAnnEnabled {
		t.Fatalf("template %v, relays %v, global discovery %v", cfg.Defaults.Device.AllowedNetworks,
			cfg.Options.RelaysEnabled, cfg.Options.GlobalAnnEnabled)
	}
	if err := Stop(); err != nil {
		t.Fatal(err)
	}

	if err := Start(home, testNetwork, ""); err != nil {
		t.Fatal(err)
	}
	cfg = instance.cfg.RawCopy()
	for _, device := range append(cfg.Devices, cfg.Defaults.Device) {
		if len(device.AllowedNetworks) != 0 {
			t.Fatalf("a normal start kept the restriction on %v: %v", device.DeviceID, device.AllowedNetworks)
		}
	}
	if instance.downloads.devices != nil {
		t.Fatal("a normal start limits providers")
	}
}

func TestLocalOnlyStartNeedsLocalNetworks(t *testing.T) {
	home, _, _ := localOnlyHome(t)
	t.Cleanup(func() { _ = Stop(); _ = SetLocalNetworksForTest("") })
	const localOnly = `{"listenAddresses":["tcp://127.0.0.1:0"],"localOnly":true}`
	if err := SetLocalNetworksForTest(`[]`); err != nil {
		t.Fatal(err)
	}
	if err := Start(home, localOnly, ""); err == nil || Running() {
		t.Fatalf("started with no local network: %v", err)
	}
	localNetworksMu.Lock()
	localNetworks = func() ([]string, error) { return nil, errors.New("interfaces unavailable") }
	localNetworksMu.Unlock()
	if err := Start(home, localOnly, ""); err == nil || Running() {
		t.Fatalf("started without the interface list: %v", err)
	}
	// An enumeration that finds no interface fails before the fixed loopback
	// and link-local networks are added.
	if err := SetLocalNetworksForTest(""); err != nil {
		t.Fatal(err)
	}
	enumerate := interfaceAddrs
	t.Cleanup(func() { interfaceAddrs = enumerate })
	interfaceAddrs = func() ([]*net.IPNet, error) { return nil, nil }
	if err := Start(home, localOnly, ""); err == nil || Running() {
		t.Fatalf("started with no running interface: %v", err)
	}
	if _, err := os.Stat(filepath.Join(home, "config.xml")); err != nil {
		t.Fatal(err)
	}
}

func TestLocalOnlySessionTurnsQUICOff(t *testing.T) {
	home, _, _ := localOnlyHome(t)
	t.Cleanup(func() { _ = Stop(); _ = SetLocalNetworksForTest("") })
	if err := SetLocalNetworksForTest(`["127.0.0.0/8"]`); err != nil {
		t.Fatal(err)
	}
	for _, step := range []struct {
		network string
		quic    bool
	}{
		{`{"listenAddresses":["tcp://127.0.0.1:0","quic://127.0.0.1:0"],"localOnly":true}`, false},
		{`{"listenAddresses":["tcp://127.0.0.1:0","quic://127.0.0.1:0"]}`, true},
		{`{"listenAddresses":["tcp://127.0.0.1:0","quic://127.0.0.1:0"],"localOnly":true}`, false},
	} {
		if err := Start(home, step.network, ""); err != nil {
			t.Fatal(err)
		}
		if quicEnabled() != step.quic {
			t.Fatalf("%s: QUIC enabled %v", step.network, quicEnabled())
		}
		if err := Stop(); err != nil {
			t.Fatal(err)
		}
		if !quicEnabled() {
			t.Fatalf("QUIC stays off after the session of %s", step.network)
		}
	}
}
