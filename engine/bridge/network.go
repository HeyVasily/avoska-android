//go:build noassets

package bridge

import (
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"slices"
	"strings"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/protocol"
)

type networkOptions struct {
	ListenAddresses  []string `json:"listenAddresses"`
	DiscoveryServers []string `json:"discoveryServers"`
	RelayServers     []string `json:"relayServers"`
	STUNServers      []string `json:"stunServers"`
}

func parseNetwork(raw string) (networkOptions, error) {
	var n networkOptions
	if raw != "" {
		if !json.Valid([]byte(raw)) {
			return n, fmt.Errorf("network options must be valid JSON")
		}
		dec := json.NewDecoder(strings.NewReader(raw))
		if token, _ := dec.Token(); token != json.Delim('{') {
			return n, fmt.Errorf("network options must be an object")
		}
		for dec.More() {
			token, _ := dec.Token() // Valid JSON guarantees an object key here.
			key := token.(string)
			var addresses *[]string
			switch key {
			case "listenAddresses":
				addresses = &n.ListenAddresses
			case "discoveryServers":
				addresses = &n.DiscoveryServers
			case "relayServers":
				addresses = &n.RelayServers
			case "stunServers":
				addresses = &n.STUNServers
			default:
				return n, fmt.Errorf("unknown network option %q", key)
			}
			if *addresses != nil {
				return n, fmt.Errorf("duplicate network option %q", key)
			}
			if err := dec.Decode(addresses); err != nil {
				return n, fmt.Errorf("network option %q: %w", key, err)
			}
			if *addresses == nil {
				return n, fmt.Errorf("network option %q must be an array", key)
			}
		}
	}
	for _, spec := range []struct {
		addresses []string
		schemes   []string
	}{
		{n.ListenAddresses, []string{"tcp", "tcp4", "tcp6", "quic", "quic4", "quic6"}},
		{n.DiscoveryServers, []string{"http", "https"}},
		{n.RelayServers, []string{"relay", "dynamic+https", "dynamic+http"}},
	} {
		for _, address := range spec.addresses {
			u, err := url.Parse(address)
			if err != nil || u.Hostname() == "" || !slices.Contains(spec.schemes, u.Scheme) {
				return n, fmt.Errorf("invalid network address %q", address)
			}
		}
	}
	for _, address := range n.STUNServers {
		host, port, err := net.SplitHostPort(address)
		if err != nil || host == "" || port == "" {
			return n, fmt.Errorf("invalid STUN address %q", address)
		}
	}
	return n, nil
}

func (n networkOptions) apply(o *config.OptionsConfiguration) {
	public := n.DiscoveryServers == nil && n.RelayServers == nil && n.STUNServers == nil
	listeners := n.ListenAddresses
	if listeners == nil {
		for _, address := range config.DefaultListenAddresses {
			if !strings.HasPrefix(address, "dynamic+") {
				listeners = append(listeners, address)
			}
		}
	}
	if public {
		n.DiscoveryServers = []string{"default"}
		n.STUNServers = []string{"default"}
		for _, address := range config.DefaultListenAddresses {
			if strings.HasPrefix(address, "dynamic+") {
				n.RelayServers = append(n.RelayServers, address)
			}
		}
	}
	o.RawListenAddresses = xmlAddresses(append(listeners, n.RelayServers...))
	o.RawGlobalAnnServers = xmlAddresses(n.DiscoveryServers)
	o.GlobalAnnEnabled = len(n.DiscoveryServers) > 0
	o.RelaysEnabled = len(n.RelayServers) > 0
	o.RawStunServers = xmlAddresses(n.STUNServers)
	o.StunKeepaliveStartS = 0
	if len(n.STUNServers) != 0 {
		defaults := config.New(protocol.EmptyDeviceID).Options
		o.NATEnabled = defaults.NATEnabled
		o.StunKeepaliveStartS = defaults.StunKeepaliveStartS
		o.StunKeepaliveMinS = defaults.StunKeepaliveMinS
	}
}

func xmlAddresses(addresses []string) []string {
	if len(addresses) == 0 {
		// An absent XML element reloads as "default".
		return []string{""}
	}
	return addresses
}
