// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"testing"

	"golang.org/x/sys/unix"
)

func TestRepairKeychainOwner(t *testing.T) {
	const attr = "user.idroid.owner"
	want := []byte{64, 0, 0, 0, 64, 0, 0, 0}
	for _, tc := range []string{
		"missing", "partial", "explicit root", "short owner", "different mode", "guest mode",
		"no db", "no wal", "no shm", "symlink", "hardlink", "directory link", "fifo",
		"other build", "Mac", "iPad", "no version",
	} {
		t.Run(tc, func(t *testing.T) {
			root := t.TempDir()
			name, build := "iPhone OS", "24B156"
			switch tc {
			case "other build":
				build = "unknown"
			case "Mac":
				name = "macOS"
			case "iPad":
				id := filepath.Join(root, "System/Library/Caches/idroid", identityFile)
				if err := os.MkdirAll(filepath.Dir(id), 0755); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(id, []byte("machine=iPad14,1\n"), 0644); err != nil {
					t.Fatal(err)
				}
			}
			if tc != "no version" {
				version := filepath.Join(root, "System/Library/CoreServices/SystemVersion.plist")
				if err := os.MkdirAll(filepath.Dir(version), 0755); err != nil {
					t.Fatal(err)
				}
				if err := writePlist(version, map[string]any{"ProductName": name, "ProductBuildVersion": build}); err != nil {
					t.Fatal(err)
				}
			}
			dir := filepath.Join(root, "private/var/Keychains")
			if tc == "directory link" {
				outside := t.TempDir()
				if err := os.Symlink(outside, filepath.Join(root, "private")); err != nil {
					t.Fatal(err)
				}
				dir = filepath.Join(outside, "var/Keychains")
			}
			if err := os.MkdirAll(dir, 0700); err != nil {
				t.Fatal(err)
			}
			db := filepath.Join(dir, "keychain-2.db")
			files := []string{db, db + "-wal", db + "-shm"}
			absent := func(i int) bool {
				return tc == "no db" && i == 0 || tc == "no wal" && i == 1 || tc == "no shm" && i == 2
			}
			for i, f := range files {
				if absent(i) {
					continue
				}
				if i == 2 && tc == "fifo" {
					if err := unix.Mkfifo(f, 0600); err != nil {
						t.Fatal(err)
					}
					continue
				}
				if i == 2 && tc == "symlink" {
					outside := filepath.Join(t.TempDir(), "test")
					if err := os.Symlink(outside, f); err != nil {
						t.Fatal(err)
					}
					files[i] = outside
					f = outside
				}
				if err := os.WriteFile(f, []byte("unchanged"), 0600); err != nil {
					t.Fatal(err)
				}
			}
			var err error
			var existing []byte
			switch tc {
			case "partial":
				err = unix.Setxattr(db, attr, want, 0)
			case "explicit root", "short owner":
				existing = make([]byte, 8)
				if tc == "short owner" {
					existing = want[:4]
				}
				err = unix.Setxattr(files[2], attr, existing, 0)
			case "different mode":
				err = os.Chmod(files[2], 0644)
			case "guest mode":
				err = unix.Setxattr(files[2], "user.idroid.mode", []byte{0, 1}, 0)
			case "hardlink":
				err = os.Link(files[2], db+".alias")
				// Android can deny link(2) even for two names in the app's own
				// private directory. Hosts that allow it exercise the nlink guard.
				if runtime.GOOS == "android" && errors.Is(err, os.ErrPermission) {
					t.Skipf("cannot create a hard link in this Android sandbox: %v", err)
				}
			}
			if err != nil {
				t.Fatal(err)
			}
			for range 2 {
				err = repairKeychainOwner(root)
				if tc == "symlink" || tc == "directory link" {
					if !errors.Is(err, unix.ELOOP) && !errors.Is(err, unix.ENOTDIR) {
						t.Fatalf("link: %v", err)
					}
				} else if err != nil {
					t.Fatal(err)
				}
			}
			for i, f := range files {
				if absent(i) || tc == "fifo" && i == 2 {
					continue
				}
				var got [8]byte
				n, err := unix.Getxattr(f, attr, got[:])
				expected := want
				if existing != nil && i == 2 {
					expected = existing
				} else if tc != "missing" && tc != "partial" {
					if !errors.Is(err, noXattr) {
						t.Fatalf("unexpected attribute on %s: %x %v", f, got, err)
					}
					continue
				}
				if err != nil || n != len(expected) || !bytes.Equal(got[:n], expected) {
					t.Fatalf("%s: got %x, %v", f, got, err)
				}
				if b, err := os.ReadFile(f); err != nil || string(b) != "unchanged" {
					t.Fatalf("%s changed: %v", f, err)
				}
			}
		})
	}
}
