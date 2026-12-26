// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"errors"
	"flag"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func TestExchangeData(t *testing.T) {
	if os.Getenv("FWPREP_EXCHANGE_HELPER") == "1" {
		os.Args = append([]string{"fwprep", "exchange-data"}, flag.Args()...)
		main()
		return
	}

	home := t.TempDir()
	root := filepath.Join(home, "root")
	saved := filepath.Join(home, "iphone-backup/saved")
	live := filepath.Join(root, "private/var")
	other := filepath.Join(saved, "data")
	args := []string{"-root", root}
	write := func(name, value string) {
		t.Helper()
		if err := os.MkdirAll(filepath.Dir(name), 0700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(name, []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
	}
	const cache = "Library/Caches/com.apple.MobileGestalt.plist"
	const groups = "containers/Shared/SystemGroup"
	caches := []string{"mobile/" + cache, groups + "/group/" + cache}
	check := func(dir, want string, cached bool) {
		t.Helper()
		got, err := os.ReadFile(filepath.Join(dir, "mobile/marker"))
		if err != nil || string(got) != want {
			t.Fatalf("marker in %s: got %q, %v, want %q", dir, got, err, want)
		}
		for _, path := range caches {
			_, err := os.Lstat(filepath.Join(dir, path))
			if (cached && err != nil) || (!cached && !os.IsNotExist(err)) {
				t.Fatalf("%s/%s: %v, want cached=%v", dir, path, err, cached)
			}
		}
	}
	const identity = "db/idroid/device-identity"
	id, err := generateDeviceIdentity()
	if err != nil {
		t.Fatal(err)
	}
	version := filepath.Join(root, "System/Library/CoreServices/SystemVersion.plist")
	write(version, `<plist version="1.0"><dict><key>ProductBuildVersion</key><string>A</string></dict></plist>`)
	build := filepath.Join(saved, "build")
	write(build, "A")
	for _, dir := range []string{live, other} {
		write(filepath.Join(dir, identity), string(id.marshal()))
		write(filepath.Join(dir, "mobile/marker"), dir)
		for _, path := range caches {
			write(filepath.Join(dir, path), "old answers")
		}
	}

	reject := func(args ...string) {
		t.Helper()
		if err := exchangeDataCmd(args); err == nil || errors.Is(err, errExchangeIdentity) {
			t.Fatalf("expected ordinary failure for %v, got %v", args, err)
		}
		check(live, live, true)
		check(other, other, true)
	}
	reject()
	reject("-root", home)
	reject("-root", root, "-root", root)
	reject("-root", root, "extra")
	reject("-root", root, "-archive", "file")
	write(build, "B")
	reject(args...)
	write(build, "A")
	for _, dir := range []string{live, other} {
		write(filepath.Join(dir, identity), "")
		reject(args...)
		raw := string(id.marshal())
		padded := raw + "\n#" + strings.Repeat("x", 4096-len(raw)-3) + "\n"
		if _, err := parseDeviceIdentity([]byte(padded)); err != nil {
			t.Fatalf("invalid boundary fixture: %v", err)
		}
		write(filepath.Join(dir, identity), padded)
		reject(args...)
		write(filepath.Join(dir, identity), string(id.marshal()))
	}
	// A link to the original object still has valid contents. Reject the
	// link itself, including links in intermediate path components.
	for _, path := range []string{root, filepath.Dir(saved), saved, build, version, live, other,
		filepath.Join(live, "mobile"), filepath.Join(other, "db"), filepath.Join(other, identity)} {
		if err := os.Rename(path, path+".real"); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(path+".real", path); err != nil {
			t.Fatal(err)
		}
		reject(args...)
		if err := os.Remove(path); err != nil {
			t.Fatal(err)
		}
		if err := os.Rename(path+".real", path); err != nil {
			t.Fatal(err)
		}
	}

	different := *id
	different.MacEth[5] ^= 1
	write(filepath.Join(other, identity), string(different.marshal()))
	cmd := exec.Command(os.Args[0], "-test.run=^TestExchangeData$", "--", "-root", root)
	cmd.Env = append(os.Environ(), "FWPREP_EXCHANGE_HELPER=1")
	if out, err := cmd.CombinedOutput(); cmd.ProcessState == nil || cmd.ProcessState.ExitCode() != 23 {
		t.Fatalf("identity mismatch: want exit 23, got %v: %s", err, out)
	}
	check(live, live, true)
	check(other, other, true)
	write(filepath.Join(other, identity), "# equivalent\n"+strings.ToLower(string(id.marshal())))

	if os.Geteuid() != 0 {
		// If invalidating the current copy would fail on undo, refuse the
		// initial swap before changing either copy, including its caches.
		for _, path := range caches {
			dir := filepath.Dir(filepath.Join(live, path))
			if err := os.Chmod(dir, 0500); err != nil {
				t.Fatal(err)
			}
			err := exchangeDataCmd(args)
			if e := os.Chmod(dir, 0700); e != nil {
				t.Fatal(e)
			}
			if !errors.Is(err, os.ErrPermission) {
				t.Fatalf("read-only outgoing cache directory: %v", err)
			}
			check(live, live, true)
			check(other, other, true)
		}
		// Fail first during cache deletion, then at the exchange itself.
		for _, dir := range []string{filepath.Dir(filepath.Join(other, caches[0])), saved} {
			if err := os.Chmod(dir, 0500); err != nil {
				t.Fatal(err)
			}
			err := exchangeDataCmd(args)
			if e := os.Chmod(dir, 0700); e != nil {
				t.Fatal(e)
			}
			if !errors.Is(err, os.ErrPermission) {
				t.Fatalf("read-only %s: %v", dir, err)
			}
			check(live, live, true)
			if dir == saved {
				check(other, other, false)
			}
			// Invalidation can make partial progress before an error.
			for _, path := range caches {
				write(filepath.Join(other, path), "old answers")
			}
		}
	}
	if err := os.Symlink(filepath.Join(live, "mobile"), filepath.Join(other, groups, "link")); err != nil {
		t.Fatal(err)
	}
	if err := exchangeDataCmd(args); err != nil {
		t.Fatal(err)
	}
	check(live, other, false)
	check(other, live, true)
	for _, path := range caches {
		write(filepath.Join(live, path), "rebuilt answers")
	}
	if err := exchangeDataCmd(args); err != nil {
		t.Fatal(err)
	}
	check(live, live, false)
	check(other, other, true)
}
