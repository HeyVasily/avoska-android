//go:build noassets

package bridge

import (
	"database/sql"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime/debug"
	"slices"
	"strings"
)

// databaseDir is Syncthing's database directory under the home directory
// (lib/locations: databaseName).
const databaseDir = "index-v2"

// PageSize is the memory page size the Go runtime uses.
func PageSize() int { return os.Getpagesize() }

// SetCrashOutput makes the Go runtime also write the trace of a fatal error,
// such as an unrecovered panic, to the file at path, replacing its content.
// The setting holds for the life of the process.
func SetCrashOutput(path string) (err error) {
	defer recoverTo(&err)
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	defer f.Close() // the runtime keeps its own descriptor
	if err := debug.SetCrashOutput(f, debug.CrashOptions{}); err != nil {
		return err
	}
	// With the Android library, the default can emit only the panic message.
	// Keep the crashing goroutine's frames in the saved trace as well.
	debug.SetTraceback("single")
	return nil
}

// PanicForTest panics on a new goroutine, which ends the process. Only the
// instrumented crash test calls it.
func PanicForTest(message string) {
	go func() { panic("PanicForTest: " + message) }()
}

// CheckDatabase runs SQLite's integrity check on every database file of the
// Syncthing home, with Syncthing stopped. It returns one "name: result" line
// per file and fails unless every result is "ok". Opening a database after a
// crash recovers it from its write-ahead log first, as Syncthing would.
func CheckDatabase(home string) (result string, err error) {
	defer recoverTo(&err)
	mu.Lock()
	defer mu.Unlock()
	if instance != nil {
		return "", ErrRunning
	}
	names, err := filepath.Glob(filepath.Join(home, databaseDir, "*.db"))
	if err != nil {
		return "", err
	}
	if len(names) == 0 {
		return "", fmt.Errorf("no database in %s", filepath.Join(home, databaseDir))
	}
	driver, err := sqliteDriver()
	if err != nil {
		return "", err
	}
	var lines []string
	var failed []string
	for _, name := range names {
		res, err := integrity(driver, name)
		if err != nil {
			res = err.Error()
		}
		base := filepath.Base(name)
		lines = append(lines, base+": "+res)
		if res != "ok" {
			failed = append(failed, base)
		}
	}
	result = strings.Join(lines, "\n")
	if len(failed) > 0 {
		return result, fmt.Errorf("integrity check failed for %s:\n%s", strings.Join(failed, ", "), result)
	}
	return result, nil
}

// sqliteDriver is the driver Syncthing registered: sqlite3 with cgo, as on
// Android, otherwise sqlite.
func sqliteDriver() (string, error) {
	drivers := sql.Drivers()
	for _, d := range []string{"sqlite3", "sqlite"} {
		if slices.Contains(drivers, d) {
			return d, nil
		}
	}
	return "", errors.New("no SQLite driver registered")
}

func integrity(driver, path string) (string, error) {
	db, err := sql.Open(driver, "file:"+path+"?mode=rw")
	if err != nil {
		return "", err
	}
	defer db.Close()
	rows, err := db.Query("PRAGMA integrity_check")
	if err != nil {
		return "", err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var line string
		if err := rows.Scan(&line); err != nil {
			return "", err
		}
		out = append(out, line)
	}
	if err := rows.Err(); err != nil {
		return "", err
	}
	return strings.Join(out, "; "), nil
}
