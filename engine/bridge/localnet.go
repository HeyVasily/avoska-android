//go:build noassets

package bridge

import (
	"encoding/json"
	"errors"
	"net"
	"slices"
	"sync"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/osutil"
	"github.com/syncthing/syncthing/lib/protocol"
)

// The networks Syncthing classifies as local (lib/connections isLAN):
// loopback, link-local, the always-local networks and the subnets of the
// running interfaces that are not point-to-point.
var (
	localNetworksMu sync.Mutex
	localNetworks   = interfaceNetworks
)

// interfaceAddrs lists the addresses of the running interfaces that are not
// point-to-point; tests replace it.
var interfaceAddrs = func() ([]*net.IPNet, error) { return osutil.GetInterfaceAddrs(false) }

func interfaceNetworks() ([]string, error) {
	nets, err := interfaceAddrs()
	if err != nil {
		return nil, err
	}
	if len(nets) == 0 {
		return nil, errors.New("no running network interface")
	}
	list := []string{"127.0.0.0/8", "::1/128", "169.254.0.0/16", "fe80::/10"}
	for _, n := range nets {
		subnet := (&net.IPNet{IP: n.IP.Mask(n.Mask), Mask: n.Mask}).String()
		if !slices.Contains(list, subnet) {
			list = append(list, subnet)
		}
	}
	return list, nil
}

// SetLocalNetworksForTest replaces the local networks of the next local-only
// starts with a JSON array of CIDR networks; "" restores the interface list.
// Only host tests call it.
func SetLocalNetworksForTest(networksJSON string) (err error) {
	defer recoverTo(&err)
	localNetworksMu.Lock()
	defer localNetworksMu.Unlock()
	if networksJSON == "" {
		localNetworks = interfaceNetworks
		return nil
	}
	var list []string
	if err := json.Unmarshal([]byte(networksJSON), &list); err != nil {
		return err
	}
	localNetworks = func() ([]string, error) { return slices.Clone(list), nil }
	return nil
}

// allowedNetworks is the allow list of a session: the networks it names or
// else the local ones, or nil (no restriction) outside local-only mode.
func allowedNetworks(network networkOptions, o config.OptionsConfiguration) ([]string, error) {
	if !network.LocalOnly {
		return nil, nil
	}
	list := slices.Clone(network.LocalNetworks)
	if list == nil {
		localNetworksMu.Lock()
		var err error
		list, err = localNetworks()
		localNetworksMu.Unlock()
		if err != nil {
			return nil, err
		}
		for _, n := range o.AlwaysLocalNets {
			if !slices.Contains(list, n) {
				list = append(list, n)
			}
		}
	}
	// An empty list means no restriction to Syncthing.
	if len(list) == 0 {
		return nil, errors.New("no local network to connect over")
	}
	return list, nil
}

// restrictDevices sets allowed on every remote device and on the template
// for new ones; nil clears the restriction.
func restrictDevices(c *config.Configuration, myID protocol.DeviceID, allowed []string) {
	for i := range c.Devices {
		if c.Devices[i].DeviceID != myID {
			c.Devices[i].AllowedNetworks = slices.Clone(allowed)
		}
	}
	c.Defaults.Device.AllowedNetworks = slices.Clone(allowed)
}
