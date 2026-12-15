//go:build noassets

package bridge

import (
	"encoding/json"
	"errors"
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
	// LocalOnly starts a session that connects only over local networks:
	// no discovery, relay or STUN servers, no NAT, TCP listeners only, and
	// every device limited to the local subnets (see localNetworks).
	LocalOnly bool `json:"localOnly"`
	// LocalNetworks, CIDR subnets, replaces the local subnets a local-only
	// session allows; nil keeps them.
	LocalNetworks []string `json:"localNetworks,omitempty"`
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
		seen := map[string]bool{}
		for dec.More() {
			token, _ := dec.Token() // Valid JSON guarantees an object key here.
			key := token.(string)
			if seen[key] {
				return n, fmt.Errorf("duplicate network option %q", key)
			}
			seen[key] = true
			var addresses *[]string
			switch key {
			case "localOnly":
				var on *bool
				if err := dec.Decode(&on); err != nil {
					return n, fmt.Errorf("network option %q: %w", key, err)
				}
				if on == nil {
					return n, fmt.Errorf("network option %q must be true or false", key)
				}
				n.LocalOnly = *on
				continue
			case "listenAddresses":
				addresses = &n.ListenAddresses
			case "discoveryServers":
				addresses = &n.DiscoveryServers
			case "relayServers":
				addresses = &n.RelayServers
			case "stunServers":
				addresses = &n.STUNServers
			case "localNetworks":
				addresses = &n.LocalNetworks
			default:
				return n, fmt.Errorf("unknown network option %q", key)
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
		check     func(*url.URL) error
	}{
		{n.ListenAddresses, []string{"tcp", "tcp4", "tcp6", "quic", "quic4", "quic6"}, nil},
		{n.DiscoveryServers, []string{"http", "https"}, checkDiscoveryServer},
		{n.RelayServers, []string{"relay", "dynamic+https", "dynamic+http"}, checkRelayServer},
	} {
		for _, address := range spec.addresses {
			u, err := url.Parse(address)
			if err != nil || u.Hostname() == "" || !slices.Contains(spec.schemes, u.Scheme) {
				return n, fmt.Errorf("invalid network address %q", address)
			}
			if spec.check != nil {
				if err := spec.check(u); err != nil {
					return n, fmt.Errorf("invalid network address %q: %w", address, err)
				}
			}
		}
	}
	if n.LocalNetworks != nil && !n.LocalOnly {
		return n, errors.New("localNetworks needs localOnly")
	}
	for _, network := range n.LocalNetworks {
		if _, _, err := net.ParseCIDR(network); err != nil {
			return n, fmt.Errorf("invalid local network %q", network)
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

// The rules Syncthing applies only when it starts using a server
// (lib/discover/global.go parseOptions, lib/relay/client), checked up front.
func checkDiscoveryServer(u *url.URL) error {
	q := u.Query()
	if id := q.Get("id"); id != "" {
		if _, err := protocol.DeviceIDFromString(id); err != nil {
			return errors.New("id is not a valid device ID")
		}
	}
	insecure := q.Get("id") != "" || queryBool(q, "insecure")
	if u.Scheme == "http" && (!insecure || !queryBool(q, "noannounce")) {
		return errors.New("http needs insecure (or id) and noannounce")
	}
	return nil
}

func checkRelayServer(u *url.URL) error {
	if u.Scheme != "relay" {
		return nil
	}
	if u.Port() == "" {
		return errors.New("a relay needs a port")
	}
	if id := u.Query().Get("id"); id != "" {
		if _, err := protocol.DeviceIDFromString(id); err != nil {
			return errors.New("id is not a valid device ID")
		}
	}
	return nil
}

// queryBool is Syncthing's reading of a flag: present and not "false".
func queryBool(q url.Values, key string) bool {
	_, ok := q[key]
	return ok && q.Get(key) != "false"
}

// ValidateNetwork checks network options as Start would, without starting
// Syncthing. It returns nil for options Start accepts.
func ValidateNetwork(networkJSON string) (err error) {
	defer recoverTo(&err)
	_, err = parseNetwork(networkJSON)
	return err
}

func (n networkOptions) apply(o *config.OptionsConfiguration) {
	if n.LocalOnly {
		n.DiscoveryServers, n.RelayServers, n.STUNServers = []string{}, []string{}, []string{}
	}
	public := n.DiscoveryServers == nil && n.RelayServers == nil && n.STUNServers == nil
	listeners := n.ListenAddresses
	if listeners == nil {
		listeners = directDefaults()
	}
	if n.LocalOnly {
		listeners = tcpListeners(listeners)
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
	defaults := config.New(protocol.EmptyDeviceID).Options
	o.NATEnabled = defaults.NATEnabled && !n.LocalOnly
	if len(n.STUNServers) != 0 {
		o.StunKeepaliveStartS = defaults.StunKeepaliveStartS
		o.StunKeepaliveMinS = defaults.StunKeepaliveMinS
	}
}

// directDefaults is Syncthing's default listen list without the relay pool.
func directDefaults() []string {
	var direct []string
	for _, address := range config.DefaultListenAddresses {
		if !strings.HasPrefix(address, "dynamic+") {
			direct = append(direct, address)
		}
	}
	return direct
}

// tcpListeners keeps the TCP listen addresses, with "default" expanded. A
// QUIC connection can move to another address after admission, so a
// local-only session accepts only TCP; the phone still dials QUIC, which
// ends with the run when the phone's own network changes.
func tcpListeners(addresses []string) []string {
	tcp := []string{}
	for _, address := range addresses {
		if address == "default" {
			tcp = append(tcp, tcpListeners(directDefaults())...)
		} else if u, err := url.Parse(address); err == nil && slices.Contains([]string{"tcp", "tcp4", "tcp6"}, u.Scheme) {
			tcp = append(tcp, address)
		}
	}
	return tcp
}

func xmlAddresses(addresses []string) []string {
	if len(addresses) == 0 {
		// An absent XML element reloads as "default".
		return []string{""}
	}
	return addresses
}
