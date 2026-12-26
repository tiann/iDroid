// SPDX-License-Identifier: GPL-3.0-or-later

package backup

import (
	"archive/tar"
	"bytes"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"filippo.io/age"
	"golang.org/x/sys/unix"
)

func TestStage(t *testing.T) {
	b := fixture(t)
	want, err := Verify(bytes.NewReader(b), "24B156", testPassword, 12)
	must(t, err)
	parent := t.TempDir()
	dir, got, err := Stage(bytes.NewReader(b), parent, "24B156", testPassword, 12)
	must(t, err)
	if got != want || got.Entries != 6 || got.Bytes != 12 {
		t.Fatalf("stats %+v / %+v", got, want)
	}
	mobile := filepath.Join(dir, "data/mobile")
	if n, err := unix.Getxattr(mobile, "user.idroid.empty", nil); err != nil || n != 0 {
		t.Fatalf("empty directory attribute: %d bytes, %v", n, err)
	}
	info, err := os.Stat(mobile)
	must(t, err)
	if info.Mode() != os.ModeDir|os.ModeSticky|0750 {
		t.Fatalf("directory mode changed: %v", info.Mode())
	}
	name := filepath.Join(mobile, "note")
	v, err := os.ReadFile(name)
	must(t, err)
	if string(v) != "private text" {
		t.Fatal("content changed")
	}
	a, err := os.Stat(name)
	must(t, err)
	other, err := os.Stat(filepath.Join(dir, "data/mobile/other"))
	must(t, err)
	if !os.SameFile(a, other) || a.Mode().Perm() != 0444 {
		t.Fatal("lost file metadata")
	}
	var mode [2]byte
	n, err := unix.Getxattr(name, "user.idroid.mode", mode[:])
	must(t, err)
	if n != 2 || mode != [2]byte{0, 255} {
		t.Fatal("lost guest mode")
	}
	var attr [32]byte
	n, err = unix.Getxattr(name, "user.key=with=equals", attr[:])
	must(t, err)
	if string(attr[:n]) != "attribute value" {
		t.Fatal("lost attribute with '=' in the name")
	}
	dest, err := os.Readlink(filepath.Join(dir, "data/timezone"))
	must(t, err)
	if dest != "/usr/share/zoneinfo/UTC" {
		t.Fatal("symlink changed")
	}
	first, err := os.Lstat(filepath.Join(dir, "data/timezone"))
	must(t, err)
	second, err := os.Lstat(filepath.Join(dir, "data/tz"))
	must(t, err)
	if !os.SameFile(first, second) || second.Mode()&os.ModeSymlink == 0 {
		t.Fatal("hard-linked symlink became a copy or followed its target")
	}
}

func TestStageHardLinkFailure(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	must(t, err)
	defer root.Close()
	must(t, root.WriteFile("note", nil, 0600))
	// An unrelated link error must not get the device-policy diagnostic.
	if err := stageHardLink(root, "note", "note"); !errors.Is(err, os.ErrExist) || errors.Is(err, ErrHardLink) {
		t.Fatalf("existing destination: %v", err)
	}
	if os.Geteuid() == 0 {
		t.Skip("root can write to a read-only directory")
	}
	must(t, root.Mkdir("readonly", 0500))
	err = stageHardLink(root, "note", "readonly/alias")
	if !errors.Is(err, ErrHardLink) || !errors.Is(err, os.ErrPermission) {
		t.Fatalf("denied hard link: %v", err)
	}
	if _, err = root.Lstat("readonly/alias"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("unexpected alias: %v", err)
	}
}

func TestRejectArchive(t *testing.T) {
	good := fixture(t)
	corrupt := bytes.Clone(good)
	corrupt[len(corrupt)-1] ^= 1
	for _, c := range []struct {
		name        string
		data        []byte
		build, pass string
		limit       int64
	}{
		{"password", good, "24B156", "wrong", 12},
		{"build", good, "other", testPassword, 12},
		{"space", good, "24B156", testPassword, 11},
		{"truncated", good[:len(good)-1], "24B156", testPassword, 12},
		{"corrupt", corrupt, "24B156", testPassword, 12},
		{"trailing", append(bytes.Clone(good), 0), "24B156", testPassword, 12},
	} {
		t.Run(c.name, func(t *testing.T) {
			if _, err := Verify(bytes.NewReader(c.data), c.build, c.pass, c.limit); err == nil {
				t.Fatal("verified invalid archive")
			}
			parent := t.TempDir()
			if _, _, err := Stage(bytes.NewReader(c.data), parent, c.build, c.pass, c.limit); err == nil {
				t.Fatal("accepted invalid archive")
			}
			files, err := os.ReadDir(parent)
			must(t, err)
			if len(files) != 0 {
				t.Fatal("partial output left behind")
			}
		})
	}
}

func TestRejectUnsafePaths(t *testing.T) {
	for _, h := range []*tar.Header{
		{Name: "data/../outside", Typeflag: tar.TypeReg},
		{Name: "/outside", Typeflag: tar.TypeReg},
		{Name: "data/alias/file", Typeflag: tar.TypeReg},
		{Name: "data/alias", Typeflag: tar.TypeDir},
		{Name: "data/link", Typeflag: tar.TypeLink, Linkname: "data"},
		{Name: "data/link", Typeflag: tar.TypeLink, Linkname: "data/not-yet-written"},
		{Name: "data/file", Typeflag: tar.TypeReg, PAXRecords: map[string]string{encodedXattrPrefix + "!": "bad"}},
		{Name: "data/file", Typeflag: tar.TypeReg, PAXRecords: map[string]string{attributeRecord("security.key=x"): "bad"}},
		{Name: "data/file", Typeflag: tar.TypeReg, PAXRecords: map[string]string{attributeRecord("user.a=\x00b"): "bad"}},
		{Name: "data/file", Typeflag: tar.TypeReg, Xattrs: map[string]string{"security.test": "bad"}},
		{Name: "data/file", Typeflag: tar.TypeReg, Xattrs: map[string]string{"security.test": ""}},
		{Name: "data/file", Typeflag: tar.TypeSymlink, Linkname: "alias", Xattrs: map[string]string{"user.test": ""}},
	} {
		var b bytes.Buffer
		recipient, err := age.NewScryptRecipient(testPassword)
		must(t, err)
		recipient.SetWorkFactor(10)
		stream, err := age.Encrypt(&b, recipient)
		must(t, err)
		w := tar.NewWriter(stream)
		must(t, w.WriteHeader(&tar.Header{Name: manifest, Size: 1}))
		_, err = w.Write([]byte("A"))
		must(t, err)
		must(t, w.WriteHeader(&tar.Header{Name: "data", Typeflag: tar.TypeDir}))
		must(t, w.WriteHeader(&tar.Header{Name: "data/alias", Typeflag: tar.TypeSymlink, Linkname: ".."}))
		must(t, w.WriteHeader(h))
		must(t, w.Close())
		must(t, stream.Close())
		if _, err := Verify(bytes.NewReader(b.Bytes()), "A", testPassword, 100); err == nil {
			t.Fatalf("verified %+v", h)
		}
		parent := t.TempDir()
		if _, _, err := Stage(&b, parent, "A", testPassword, 100); err == nil {
			t.Fatalf("staged %+v", h)
		}
		files, err := os.ReadDir(parent)
		must(t, err)
		if len(files) != 0 {
			t.Fatal("partial output left after rejecting unsafe entry")
		}
	}
}

func BenchmarkVerifyPAXPaths(b *testing.B) {
	var out bytes.Buffer
	r, err := age.NewScryptRecipient(testPassword)
	if err != nil {
		b.Fatal(err)
	}
	r.SetWorkFactor(10)
	stream, err := age.Encrypt(&out, r)
	if err != nil {
		b.Fatal(err)
	}
	w := tar.NewWriter(stream)
	write := func(h *tar.Header) {
		if err := w.WriteHeader(h); err != nil {
			b.Fatal(err)
		}
	}
	write(&tar.Header{Name: manifest, Size: 1})
	if _, err := w.Write([]byte("A")); err != nil {
		b.Fatal(err)
	}
	write(&tar.Header{Name: "data", Typeflag: tar.TypeDir})
	attrs := map[string]string{"user.note": strings.Repeat("x", 3072)}
	for i := range 4096 {
		write(&tar.Header{Name: fmt.Sprintf("data/長い名前-%d", i), Typeflag: tar.TypeReg, Xattrs: attrs})
	}
	if err := errors.Join(w.Close(), stream.Close()); err != nil {
		b.Fatal(err)
	}
	b.ReportAllocs()
	b.SetBytes(int64(out.Len()))
	for b.Loop() {
		if _, err := Verify(bytes.NewReader(out.Bytes()), "A", testPassword, 1); err != nil {
			b.Fatal(err)
		}
	}
}

func TestGuestPipes(t *testing.T) {
	source := t.TempDir()
	data, err := os.OpenRoot(source)
	must(t, err)
	defer data.Close()
	const inbox = "mobile/Media/iDroidInbox"
	const cache = "mobile/Containers/Data/Application/test/Library/Caches"
	for _, dir := range []string{inbox, cache} {
		must(t, data.MkdirAll(dir, 0700))
	}
	pipes := []string{inbox + "/.wake", cache + "/idroid-clip-in", cache + "/idroid-clip-out"}
	for _, name := range pipes {
		must(t, unix.Mkfifo(filepath.Join(source, name), 0600))
	}
	must(t, data.WriteFile(inbox+"/note", []byte("kept"), 0600))
	must(t, data.WriteFile(cache+"/regular", []byte("also kept"), 0600))
	r, err := age.NewScryptRecipient(testPassword)
	must(t, err)
	r.SetWorkFactor(10)
	var out bytes.Buffer
	must(t, writeArchive(&out, data, "24B156", r))
	dir, _, err := Stage(&out, t.TempDir(), "24B156", testPassword, 1024)
	must(t, err)
	for _, name := range pipes {
		if _, err := os.Lstat(filepath.Join(dir, "data", name)); !os.IsNotExist(err) {
			t.Fatalf("restored pipe %q: %v", name, err)
		}
		if info, err := data.Lstat(name); err != nil || info.Mode()&os.ModeNamedPipe == 0 {
			t.Fatalf("source pipe %q changed", name)
		}
	}
	for name, want := range map[string]string{inbox + "/note": "kept", cache + "/regular": "also kept"} {
		got, err := os.ReadFile(filepath.Join(dir, "data", name))
		must(t, err)
		if string(got) != want {
			t.Fatalf("lost sibling %q", name)
		}
	}
}
