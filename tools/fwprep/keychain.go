// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"encoding/binary"
	"errors"

	"golang.org/x/sys/unix"
)

// Older iPhone Data volumes can have a 0600 keychain database and WAL files
// without guest ownership. They then look root-owned to access(2). SQLite
// opens the shared-memory file read-only and retries F_OFD_SETLKWTIMEOUT
// with EBADF, holding up keychain requests in securityd.
// The 24B156 iPhone launch job runs as _securityd (64:64 in /etc/passwd).
func repairKeychainOwner(root string) error {
	// Only this firmware's service account has been verified. iPadOS also
	// reports "iPhone OS", so require the phone identity as well.
	if name, build := systemProduct(root); name != "iPhone OS" || build != "24B156" || !phoneIdentity(root) {
		return nil
	}
	const dirFlags = unix.O_RDONLY | unix.O_DIRECTORY | unix.O_NOFOLLOW | unix.O_CLOEXEC
	dir, err := unix.Open(root, dirFlags, 0)
	if err != nil {
		return err
	}
	for _, part := range []string{"private", "var", "Keychains"} {
		next, err := unix.Openat(dir, part, dirFlags, 0)
		unix.Close(dir)
		if errors.Is(err, unix.ENOENT) {
			return nil
		}
		if err != nil {
			return err
		}
		dir = next
	}
	defer unix.Close(dir)

	const attr = "user.idroid.owner"
	var owner [8]byte
	binary.LittleEndian.PutUint32(owner[:4], 64)
	binary.LittleEndian.PutUint32(owner[4:], 64)
	// Check the whole set before changing anything. Never follow a link or
	// replace an explicit owner. An interrupted repair can resume next boot.
	var missing []int
	for _, name := range []string{"keychain-2.db", "keychain-2.db-wal", "keychain-2.db-shm"} {
		fd, err := unix.Openat(dir, name, unix.O_RDONLY|unix.O_NONBLOCK|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
		if errors.Is(err, unix.ENOENT) {
			return nil
		}
		if err != nil {
			return err
		}
		defer unix.Close(fd)
		var st unix.Stat_t
		if err := unix.Fstat(fd, &st); err != nil {
			return err
		}
		if st.Mode&unix.S_IFMT != unix.S_IFREG || st.Nlink != 1 || st.Mode&07777 != 0600 {
			return nil
		}
		// set_guest_mode can grant the host 0600 for a more restrictive
		// guest mode. Leave any such override alone.
		if _, err := unix.Fgetxattr(fd, "user.idroid.mode", nil); !errors.Is(err, noXattr) {
			return err
		}
		var old [8]byte
		n, err := unix.Fgetxattr(fd, attr, old[:])
		switch {
		case errors.Is(err, noXattr):
			missing = append(missing, fd)
		case err != nil:
			return err
		case n != len(old) || old != owner:
			return nil
		}
	}
	for _, fd := range missing {
		if err := unix.Fsetxattr(fd, attr, owner[:], unix.XATTR_CREATE); err != nil {
			return err
		}
	}
	return nil
}
