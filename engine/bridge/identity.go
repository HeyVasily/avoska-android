//go:build noassets

package bridge

import (
	"bytes"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"

	"github.com/syncthing/syncthing/lib/config"
	"github.com/syncthing/syncthing/lib/protocol"
)

// The names lib/locations gives these files in the home.
const (
	certFile   = "cert.pem"
	keyFile    = "key.pem"
	configFile = "config.xml"
	// newSuffix marks a file of an install that has not finished.
	newSuffix = ".new"
)

// errIdentity names no detail, so no part of a key can reach a log.
var errIdentity = errors.New("the certificate and the key are not a valid pair")

// IdentityID is the device ID of a certificate and its private key, both PEM.
// It fails when Syncthing could not load the pair. Needs no running instance.
func IdentityID(certPEM, keyPEM string) (id string, err error) {
	defer recoverTo(&err)
	device, err := identityID([]byte(certPEM), []byte(keyPEM))
	if err != nil {
		return "", err
	}
	return device.String(), nil
}

func identityID(certPEM, keyPEM []byte) (protocol.DeviceID, error) {
	// What tls.LoadX509KeyPair, Syncthing's own loader, does with the files.
	pair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		return protocol.EmptyDeviceID, errIdentity
	}
	return protocol.NewDeviceID(pair.Certificate[0]), nil
}

// InstallIdentity gives Syncthing in home another device ID and returns it.
// The database, the computers and the folders stay; the previous ID leaves
// the config, where it would become a computer. It fails while Syncthing
// runs, and with a pair that is not valid, and then changes nothing. After a
// failure or a kill midway the files need the same call again before a Start;
// repeating a finished install changes nothing.
func InstallIdentity(home, certPEM, keyPEM string) (id string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance != nil {
		return "", ErrRunning
	}
	return installIdentity(home, []byte(certPEM), []byte(keyPEM), func(string) {})
}

// installIdentity reports each step it finished to reached, where the tests kill it.
func installIdentity(home string, certPEM, keyPEM []byte, reached func(step string)) (string, error) {
	id, err := identityID(certPEM, keyPEM)
	if err != nil {
		return "", err
	}
	certPath, keyPath := filepath.Join(home, certFile), filepath.Join(home, keyFile)
	oldCert, err := readIfExists(certPath)
	if err != nil {
		return "", err
	}
	oldKey, err := readIfExists(keyPath)
	if err != nil {
		return "", err
	}
	if bytes.Equal(oldCert, certPEM) && bytes.Equal(oldKey, keyPEM) {
		return id.String(), removeIdentityLeftovers(home)
	}
	if err := os.MkdirAll(home, 0o700); err != nil {
		return "", err
	}
	if block, _ := pem.Decode(oldCert); block != nil {
		if cert, err := x509.ParseCertificate(block.Bytes); err == nil {
			if err := forgetOwnDevice(filepath.Join(home, configFile), protocol.NewDeviceID(cert.Raw), id); err != nil {
				return "", err
			}
		}
	}
	reached("config")
	for path, data := range map[string][]byte{keyPath: keyPEM, certPath: certPEM} {
		if err := writeSynced(path+newSuffix, data); err != nil {
			return "", err
		}
	}
	reached("written")
	if err := os.Rename(keyPath+newSuffix, keyPath); err != nil {
		return "", err
	}
	reached("key")
	if err := os.Rename(certPath+newSuffix, certPath); err != nil {
		return "", err
	}
	if err := syncDir(home); err != nil {
		return "", err
	}
	reached("cert")
	return id.String(), nil
}

// forgetOwnDevice removes the previous own device from config.xml, and an
// entry the new one has there as another device. Start adds the own device.
func forgetOwnDevice(path string, previous, next protocol.DeviceID) error {
	data, err := readIfExists(path)
	if err != nil || data == nil {
		return err
	}
	cfg, _, err := config.ReadXML(bytes.NewReader(data), previous)
	if err != nil {
		return errors.New("the config could not be read")
	}
	own := func(id protocol.DeviceID) bool { return id == previous || id == next }
	cfg.Devices = slices.DeleteFunc(cfg.Devices, func(d config.DeviceConfiguration) bool { return own(d.DeviceID) })
	folders := []*config.FolderConfiguration{&cfg.Defaults.Folder}
	for i := range cfg.Folders {
		folders = append(folders, &cfg.Folders[i])
	}
	for _, f := range folders {
		f.Devices = slices.DeleteFunc(f.Devices, func(d config.FolderDeviceConfiguration) bool { return own(d.DeviceID) })
	}
	var out bytes.Buffer
	if err := cfg.WriteXML(&out); err != nil {
		return fmt.Errorf("config: %w", err)
	}
	return writeFileSync(path, out.Bytes())
}

// removeIdentityLeftovers deletes what an install cut short left beside the pair.
func removeIdentityLeftovers(home string) error {
	return errors.Join(
		removeIfExists(filepath.Join(home, keyFile+newSuffix)),
		removeIfExists(filepath.Join(home, certFile+newSuffix)),
	)
}

func readIfExists(path string) ([]byte, error) {
	data, err := os.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	return data, err
}
