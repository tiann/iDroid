// SPDX-License-Identifier: GPL-3.0-or-later

package backup

import (
	"archive/tar"
	"bytes"
	"io"
	"os"
	"strings"
	"testing"
	"time"

	"filippo.io/age"
	"golang.org/x/sys/unix"
)

const testPassword = "synthetic guest only"

func fixture(t *testing.T) []byte {
	t.Helper()
	root, err := os.OpenRoot(t.TempDir())
	must(t, err)
	defer root.Close()
	must(t, root.Mkdir("mobile", 0750))
	dir, err := root.Open("mobile")
	must(t, err)
	must(t, unix.Fsetxattr(int(dir.Fd()), "user.idroid.empty", nil, 0))
	must(t, dir.Chmod(0750|os.ModeSticky))
	must(t, dir.Close())
	must(t, root.WriteFile("mobile/note", []byte("private text"), 0600))
	f, err := root.Open("mobile/note")
	must(t, err)
	must(t, unix.Fsetxattr(int(f.Fd()), "user.idroid.mode", []byte{0, 255}, 0))
	must(t, unix.Fsetxattr(int(f.Fd()), "user.key=with=equals", []byte("attribute value"), 0))
	must(t, f.Chmod(0444))
	must(t, f.Close())
	must(t, root.Link("mobile/note", "mobile/other"))
	must(t, root.Symlink("/usr/share/zoneinfo/UTC", "timezone"))
	must(t, root.Link("timezone", "tz"))
	r, err := age.NewScryptRecipient(testPassword)
	must(t, err)
	r.SetWorkFactor(10) // cheap fixtures only
	var out bytes.Buffer
	must(t, writeArchive(&out, root, "24B156", r))
	return out.Bytes()
}

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func TestExport(t *testing.T) {
	b := fixture(t)
	if bytes.Contains(b, []byte("private text")) {
		t.Fatal("plaintext in archive")
	}
	id, err := age.NewScryptIdentity(testPassword)
	must(t, err)
	src, err := age.Decrypt(bytes.NewReader(b), id)
	must(t, err)
	r := tar.NewReader(src)
	for _, want := range []string{manifest, "data", "data/mobile", "data/mobile/note", "data/mobile/other", "data/timezone", "data/tz"} {
		h, err := r.Next()
		must(t, err)
		if h.Name != want {
			t.Fatalf("got %q, want %q", h.Name, want)
		}
		switch want {
		case "data/mobile/note":
			if h.Xattrs["user.idroid.mode"] != "\x00\xff" {
				t.Fatal("lost binary guest mode")
			}
		case "data/mobile/other":
			if h.Typeflag != tar.TypeLink || h.Linkname != "data/mobile/note" {
				t.Fatal("hard link lost")
			}
		case "data/timezone":
			if h.Typeflag != tar.TypeSymlink || h.Linkname != "/usr/share/zoneinfo/UTC" {
				t.Fatal("guest symlink followed")
			}
		case "data/tz":
			if h.Typeflag != tar.TypeLink || h.Linkname != "data/timezone" {
				t.Fatal("symlink inode lost")
			}
		}
	}
	if _, err = r.Next(); err != io.EOF {
		t.Fatalf("unexpected tail: %v", err)
	}
}

func TestMemberBudget(t *testing.T) {
	for _, b := range []memberBudget{{entries: maxEntries - 1}, {names: maxNames - len("data")}} {
		must(t, b.add("data"))
		if err := b.add("data/x"); err != ErrFormatLimit {
			t.Fatalf("budget %+v: %v", b, err)
		}
	}
}

// A normal editor may overwrite a range without changing the file size.
// Trigger a write after the first encrypted payload chunk reaches the sink.
type editingSink struct {
	bytes.Buffer
	edit func()
}

func (w *editingSink) Write(p []byte) (int, error) {
	n, err := w.Buffer.Write(p)
	if w.Len() >= 65536 && w.edit != nil {
		w.edit()
		w.edit = nil
	}
	return n, err
}

func TestExportRejectsConcurrentEdit(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	must(t, err)
	defer root.Close()
	must(t, root.WriteFile("document", make([]byte, 256<<10), 0600))
	// Use an old mtime so even a coarse filesystem can see the change.
	past := time.Unix(1000, 0)
	must(t, root.Chtimes("document", past, past))
	r, err := age.NewScryptRecipient(testPassword)
	must(t, err)
	r.SetWorkFactor(10)
	sink := &editingSink{edit: func() {
		f, err := root.OpenFile("document", os.O_WRONLY, 0)
		must(t, err)
		_, err = f.WriteAt([]byte("edited"), 200<<10)
		must(t, err)
		must(t, f.Close())
	}}
	err = writeArchive(sink, root, "24B156", r)
	if sink.edit != nil || err == nil || !strings.Contains(err.Error(), "changed during backup") {
		t.Fatalf("edit not detected: %v", err)
	}
	if _, err := Verify(bytes.NewReader(sink.Bytes()), "24B156", testPassword, 1<<20); err == nil {
		t.Fatal("partial output verified")
	}
}
