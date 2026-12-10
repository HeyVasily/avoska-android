//go:build noassets

package engine

import (
	"encoding/xml"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/syncthing/syncthing/lib/config"
)

func TestDeviceConfigSave(t *testing.T) {
	phone := newNode(t, "phone")
	peer := newNode(t, "computer")
	phone.writeConfig(phone.baseConfig())
	path := "/rest/config/devices/" + peer.id.String()
	configFile := filepath.Join(phone.home, "config.xml")
	backup := filepath.Join(phone.home, "original.xml")

	hasPeer := func(cfg config.Configuration) bool {
		return slices.ContainsFunc(cfg.Devices, func(device config.DeviceConfiguration) bool {
			return device.DeviceID == peer.id
		})
	}

	restore := func() {
		t.Helper()
		if err := os.Remove(configFile); err != nil {
			t.Fatal(err)
		}
		if err := os.Rename(backup, configFile); err != nil {
			t.Fatal(err)
		}
	}
	putWithoutSaving := func() {
		t.Helper()
		if err := os.Rename(configFile, backup); err != nil {
			t.Fatal(err)
		}
		// A directory at the destination forces the atomic rename to fail, even as root.
		if err := os.Mkdir(configFile, 0o700); err != nil {
			t.Fatal(err)
		}
		err := phone.do(http.MethodPut, path, config.DeviceConfiguration{DeviceID: peer.id, Name: peer.name}, nil)
		if err == nil || !strings.Contains(err.Error(), ": 500 Internal Server Error:") {
			t.Fatalf("unsaved PUT should answer 500, got %v", err)
		}
		var running config.Configuration
		phone.get("/rest/config", &running)
		if !hasPeer(running) {
			t.Fatal("unsaved PUT did not change running config")
		}
	}
	saved := func() bool {
		t.Helper()
		raw, err := os.ReadFile(configFile)
		if err != nil {
			t.Fatal(err)
		}
		var cfg config.Configuration
		if err := xml.Unmarshal(raw, &cfg); err != nil {
			t.Fatal(err)
		}
		return hasPeer(cfg)
	}

	phone.startSubprocess()
	putWithoutSaving()
	phone.kill()
	restore()
	phone.startInProcess()
	var restarted config.Configuration
	phone.get("/rest/config", &restarted)
	if hasPeer(restarted) {
		t.Fatal("restart retained the unsaved device")
	}
	if err := phone.do(http.MethodDelete, path, nil, nil); err != nil {
		t.Fatalf("DELETE of an absent device: %v", err)
	}

	putWithoutSaving()
	restore()
	deadline := time.Now().Add(7 * time.Second)
	for !saved() && time.Now().Before(deadline) {
		time.Sleep(100 * time.Millisecond)
	}
	result(t, "Syncthing's delayed save persisted the device: %t", saved())
	// Restore the empty running config, then exercise the immediate empty PATCH save.
	if err := phone.do(http.MethodDelete, path, nil, nil); err != nil {
		t.Fatal(err)
	}
	putWithoutSaving()
	restore()
	if err := phone.do(http.MethodPatch, path, map[string]any{}, nil); err != nil {
		t.Fatalf("empty PATCH: %v", err)
	}
	if !saved() {
		t.Fatal("empty PATCH did not save the earlier PUT")
	}
}
