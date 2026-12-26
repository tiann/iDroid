// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"

	"github.com/blacktop/go-plist"
	"golang.org/x/sys/unix"
)

// The caller keeps the guest offline and publishes only a completed stage.
// Pin both parents so the exchange itself traverses no guest paths.
func exchangeData(root string) error {
	home, err := openGuestDir(nil, filepath.Dir(root))
	if err != nil {
		return err
	}
	defer home.Close()
	guest, err := openGuestDir(home, "root")
	if err != nil {
		return err
	}
	defer guest.Close()
	saved, err := openGuestDir(home, "iphone-backup", "saved")
	if err != nil {
		return err
	}
	defer saved.Close()
	if err := checkExchangeBuild(guest, saved); err != nil {
		return err
	}

	private, err := openGuestDir(guest, "private")
	if err != nil {
		return err
	}
	defer private.Close()
	live, err := openGuestDir(private, "var")
	if err != nil {
		return err
	}
	defer live.Close()
	incoming, err := openGuestDir(saved, "data")
	if err != nil {
		return err
	}
	defer incoming.Close()

	// Both sides must be eligible for undo. Compare normalized identities,
	// without creating or repairing either installation's identity.
	current, err := exchangeIdentity(live)
	if err != nil {
		return fmt.Errorf("live Data: %w", err)
	}
	next, err := exchangeIdentity(incoming)
	if err != nil {
		return fmt.Errorf("saved Data: %w", err)
	}
	if *current != *next {
		return errExchangeIdentity
	}
	// This copy becomes the next rollback candidate. Check permission to
	// invalidate its existing caches without deleting any active files.
	if err := visitDataGestaltCaches(live, func(fd int, _ string) error {
		return unix.Faccessat(fd, ".", unix.W_OK|unix.X_OK, 0)
	}); err != nil {
		return fmt.Errorf("check rollback MobileGestalt cache: %w", err)
	}
	if err := clearDataMobileGestaltCache(incoming); err != nil {
		return fmt.Errorf("clear incoming MobileGestalt cache: %w", err)
	}
	// A pair of ordinary renames could leave the phone without private/var.
	if err := unix.Renameat2(int(private.Fd()), "var", int(saved.Fd()), "data", unix.RENAME_EXCHANGE); err != nil {
		return fmt.Errorf("exchange Data volumes: %w", err)
	}
	return nil
}

func checkExchangeBuild(guest, saved *os.File) error {
	core, err := openGuestDir(guest, "System", "Library", "CoreServices")
	if err != nil {
		return err
	}
	defer core.Close()
	raw, err := readExchangeFile(core, "SystemVersion.plist", 1<<20)
	if err != nil {
		return err
	}
	var version struct{ ProductBuildVersion string }
	if _, err := plist.Unmarshal(raw, &version); err != nil {
		return fmt.Errorf("parse SystemVersion.plist: %w", err)
	}
	build, err := readExchangeFile(saved, "build", 4096)
	if err != nil {
		return err
	}
	if strings.TrimSpace(version.ProductBuildVersion) == "" || string(build) != version.ProductBuildVersion {
		return errors.New("saved Data volume build mismatch")
	}
	return nil
}

func exchangeIdentity(data *os.File) (*deviceIdentity, error) {
	mobile, err := openGuestDir(data, "mobile")
	if err != nil {
		return nil, fmt.Errorf("missing mobile home: %w", err)
	}
	mobile.Close()
	db, err := openGuestDir(data, "db", "idroid")
	if err != nil {
		return nil, err
	}
	defer db.Close()
	// kernel/device_id.cpp rejects a full buffer before the next EOF check.
	raw, err := readExchangeFile(db, "device-identity", 4095)
	if err != nil {
		return nil, err
	}
	id, err := parseDeviceIdentity(raw)
	if err != nil {
		// Parser diagnostics can include the contents of identity fields.
		return nil, errMalformedDeviceIdentity
	}
	return id, nil
}

func readExchangeFile(dir *os.File, name string, limit int64) ([]byte, error) {
	f, err := openGuestFile(dir, name, unix.O_NONBLOCK)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if !st.Mode().IsRegular() || st.Size() > limit {
		return nil, fmt.Errorf("invalid %s", name)
	}
	raw, err := io.ReadAll(io.LimitReader(f, limit+1))
	if int64(len(raw)) > limit {
		return nil, fmt.Errorf("%s exceeds size limit", name)
	}
	return raw, err
}
