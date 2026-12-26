// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"archive/tar"
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"filippo.io/age"

	"idroid/tools/fwprep/internal/backup"
)

func TestBackupOutsideGuest(t *testing.T) {
	base := t.TempDir()
	guest := filepath.Join(base, "guest")
	if err := os.MkdirAll(filepath.Join(guest, "private/var"), 0700); err != nil {
		t.Fatal(err)
	}
	alias := filepath.Join(base, "alias")
	if err := os.Symlink(filepath.Join(guest, "private/var"), alias); err != nil {
		t.Fatal(err)
	}
	if err := outsideGuest(guest, base); err != nil {
		t.Fatal(err)
	}
	for _, dir := range []string{guest, filepath.Join(guest, "private"), alias} {
		if outsideGuest(guest, dir) == nil {
			t.Fatalf("allowed output in %s", dir)
		}
	}
}

func TestBackupNoOverwrite(t *testing.T) {
	base := t.TempDir()
	guest := filepath.Join(base, "guest")
	sys := filepath.Join(guest, "System/Library/CoreServices")
	for _, dir := range []string{sys, filepath.Join(guest, "private/var")} {
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
	}
	version := []byte(`<plist version="1.0"><dict><key>ProductBuildVersion</key><string>24B156</string></dict></plist>`)
	if err := os.WriteFile(filepath.Join(sys, "SystemVersion.plist"), version, 0600); err != nil {
		t.Fatal(err)
	}
	archive := filepath.Join(base, "saved.age")
	if err := os.WriteFile(archive, []byte("original"), 0600); err != nil {
		t.Fatal(err)
	}
	err := runBackup("export", guest, archive, "", 0, strings.NewReader("test\n"))
	if !os.IsExist(err) {
		t.Fatalf("expected existing file error, got %v", err)
	}
	got, err := os.ReadFile(archive)
	if err != nil || string(got) != "original" {
		t.Fatal("existing backup changed")
	}
	// An invalid build fails after the exclusive create, before encryption.
	bad := bytes.Replace(version, []byte("24B156"), bytes.Repeat([]byte("X"), 129), 1)
	if err := os.WriteFile(filepath.Join(sys, "SystemVersion.plist"), bad, 0600); err != nil {
		t.Fatal(err)
	}
	output := filepath.Join(base, "partial.age")
	if err := runBackup("export", guest, output, "", 0, strings.NewReader("test\n")); err == nil {
		t.Fatal("export accepted oversized build")
	}
	if _, err := os.Lstat(output); !os.IsNotExist(err) {
		t.Fatalf("partial export left behind: %v", err)
	}
}

func TestBackupPipe(t *testing.T) {
	base := t.TempDir()
	sys := filepath.Join(base, "System/Library/CoreServices")
	if err := os.MkdirAll(sys, 0700); err != nil {
		t.Fatal(err)
	}
	version := []byte(`<plist version="1.0"><dict><key>ProductBuildVersion</key><string>24B156</string></dict></plist>`)
	if err := os.WriteFile(filepath.Join(sys, "SystemVersion.plist"), version, 0600); err != nil {
		t.Fatal(err)
	}
	// The full archive fits inside the passphrase reader's buffer.
	r, err := age.NewScryptRecipient("example")
	if err != nil {
		t.Fatal(err)
	}
	r.SetWorkFactor(10)
	var buf bytes.Buffer
	buf.WriteString("example\n")
	stream, err := age.Encrypt(&buf, r)
	if err != nil {
		t.Fatal(err)
	}
	w := tar.NewWriter(stream)
	if err = w.WriteHeader(&tar.Header{Name: "idroid-data-v1", Size: 6}); err != nil {
		t.Fatal(err)
	}
	if _, err = w.Write([]byte("24B156")); err != nil {
		t.Fatal(err)
	}
	if err = w.WriteHeader(&tar.Header{Name: "data", Typeflag: tar.TypeDir}); err != nil {
		t.Fatal(err)
	}
	if err = w.Close(); err != nil {
		t.Fatal(err)
	}
	if err = stream.Close(); err != nil {
		t.Fatal(err)
	}
	input := buf.Bytes()
	if err = runBackup("verify", base, "-", "", 1024, bytes.NewReader(input)); err != nil {
		t.Fatal(err)
	}
	parent := t.TempDir()
	if err = runBackup("stage", base, "-", parent, 1024, bytes.NewReader(input)); err != nil {
		t.Fatal(err)
	}
	dirs, err := os.ReadDir(parent)
	if err != nil || len(dirs) != 1 || !strings.HasPrefix(dirs[0].Name(), ".idroid-restore-") {
		t.Fatalf("unexpected stage: %v, %v", dirs, err)
	}
	dir := filepath.Join(parent, dirs[0].Name())
	if build, err := os.ReadFile(filepath.Join(dir, "build")); err != nil || string(build) != "24B156" {
		t.Fatalf("build marker: %q, %v", build, err)
	}
	if data, err := os.Stat(filepath.Join(dir, "data")); err != nil || !data.IsDir() {
		t.Fatalf("missing staged Data: %v", err)
	}
}

func TestBackupExitCode(t *testing.T) {
	for err, want := range map[error]int{backup.ErrFormatLimit: 20, backup.ErrHardLink: 21, os.ErrExist: 1} {
		if got := backupExitCode(fmt.Errorf("wrapped: %w", err)); got != want {
			t.Fatalf("%v: got %d, want %d", err, got, want)
		}
	}
}

func TestBackupArguments(t *testing.T) {
	for _, tc := range []struct {
		args string
		want string
	}{
		{"", "expected backup"},
		{"unknown -root root -archive -", "unknown backup action"},
		{"verify -root root -max-bytes 1", "expected -root and -archive"},
		{"export -root root -archive - -max-bytes 1", "export takes neither"},
		{"export -root root -archive - -parent dir", "export takes neither"},
		{"verify -root root -archive -", "positive -max-bytes"},
		{"verify -root root -archive - -max-bytes -1", "positive -max-bytes"},
		{"verify -root root -archive - -max-bytes 1 -parent dir", "only stage requires"},
		{"stage -root root -archive - -max-bytes 1", "only stage requires"},
	} {
		if err := backupCmd(strings.Fields(tc.args)); err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("%q: got %v, want %q", tc.args, err, tc.want)
		}
	}
}

func TestBackupPassphrase(t *testing.T) {
	base := t.TempDir()
	guest := filepath.Join(base, "guest")
	sys := filepath.Join(guest, "System/Library/CoreServices")
	if err := os.MkdirAll(sys, 0700); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(sys, "SystemVersion.plist"), map[string]any{"ProductBuildVersion": "24B156"}); err != nil {
		t.Fatal(err)
	}
	for _, input := range []string{"", "\n", "\r\n", strings.Repeat("x", 4096) + "\n"} {
		archive := filepath.Join(base, "new.age")
		err := runBackup("export", guest, archive, "", 0, strings.NewReader(input))
		if err == nil || !strings.Contains(err.Error(), "passphrase") {
			t.Fatalf("invalid passphrase of %d bytes: %v", len(input), err)
		}
		if _, err := os.Lstat(archive); !os.IsNotExist(err) {
			t.Fatalf("created an output: %v", err)
		}
	}
}
