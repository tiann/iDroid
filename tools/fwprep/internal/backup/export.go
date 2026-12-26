// SPDX-License-Identifier: GPL-3.0-or-later

// Package backup streams a stopped guest's Data volume. The caller must
// exclude concurrent boots and installs for the entire operation.
package backup

import (
	"archive/tar"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"strings"
	"syscall"

	"filippo.io/age"
	"golang.org/x/sys/unix"
)

const manifest = "idroid-data-v1"

// Use the PAX records directly. archive/tar drops zero-length values from
// Header.Xattrs, but a present, empty attribute differs from an absent one.
const xattrPrefix = "SCHILY.xattr."

// PAX forbids '=' in keys, but a guest attribute name may contain it.
// Keep ordinary names interoperable and use a distinct prefix for those
// that need encoding. Raw base64 never adds '=' padding.
const encodedXattrPrefix = "IDROID.xattr64."

func attributeRecord(name string) string {
	if strings.Contains(name, "=") {
		return encodedXattrPrefix + base64.RawStdEncoding.EncodeToString([]byte(name))
	}
	return xattrPrefix + name
}

// Export never closes dst. A failed walk must not produce an authenticated
// end of stream, even if the caller retains the partial output.
func Export(dst io.Writer, data *os.Root, build, password string) error {
	recipient, err := age.NewScryptRecipient(password)
	if err != nil {
		return err
	}
	return writeArchive(dst, data, build, recipient)
}

func writeArchive(dst io.Writer, data *os.Root, build string, recipient age.Recipient) error {
	if build == "" || len(build) > 128 {
		return errors.New("invalid firmware build")
	}
	stream, err := age.Encrypt(dst, recipient)
	if err != nil {
		return err
	}
	w := tar.NewWriter(stream)
	if err = w.WriteHeader(&tar.Header{Name: manifest, Mode: 0600, Size: int64(len(build))}); err != nil {
		return err
	}
	if _, err = io.WriteString(w, build); err != nil {
		return err
	}

	type inode struct{ dev, ino uint64 }
	links := make(map[inode]string)
	// Linux limits each list and value to 64 KiB. Reuse scratch space for
	// every inode, including the many small files without guest metadata.
	var budget memberBudget
	var names, value [65536]byte
	err = fs.WalkDir(data.FS(), ".", func(name string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		mode := info.Mode()
		// The installer and clipboard helpers recreate their named pipes
		// at startup. They have no stored contents and opening one can block.
		if mode&(os.ModeSocket|os.ModeNamedPipe) != 0 {
			return nil
		}
		var target string
		if mode&os.ModeSymlink != 0 {
			target, err = data.Readlink(name)
			if err != nil {
				return err
			}
		} else if !mode.IsRegular() && !mode.IsDir() {
			return fmt.Errorf("unsupported file type: %s", name)
		}
		h, err := tar.FileInfoHeader(info, target)
		if err != nil {
			return err
		}
		h.Name = "data"
		if name != "." {
			h.Name += "/" + name
		}
		if err := budget.add(h.Name); err != nil {
			return err
		}
		h.Format = tar.FormatPAX
		// Guest ownership lives in user.idroid.owner, never in the Android UID.
		h.Uid, h.Gid, h.Uname, h.Gname = 0, 0, "", ""
		if st, ok := info.Sys().(*syscall.Stat_t); ok && !mode.IsDir() && st.Nlink > 1 {
			key := inode{uint64(st.Dev), st.Ino}
			if first, ok := links[key]; ok {
				h.Typeflag, h.Linkname, h.Size = tar.TypeLink, first, 0
				return w.WriteHeader(h)
			}
			links[key] = h.Name
		}
		if mode&os.ModeSymlink != 0 {
			return w.WriteHeader(h)
		}
		f, err := data.Open(name)
		if err != nil {
			return err
		}
		defer f.Close()
		fd := int(f.Fd())
		n, err := unix.Flistxattr(fd, names[:])
		if err != nil {
			return fmt.Errorf("list attributes of %s: %w", name, err)
		}
		for _, attr := range strings.Split(string(names[:n]), "\x00") {
			if !strings.HasPrefix(attr, "user.") {
				continue
			}
			size, err := unix.Fgetxattr(fd, attr, value[:])
			if err != nil {
				return fmt.Errorf("read %s on %s: %w", attr, name, err)
			}
			if h.PAXRecords == nil {
				h.PAXRecords = make(map[string]string)
			}
			h.PAXRecords[attributeRecord(attr)] = string(value[:size])
		}
		if err = w.WriteHeader(h); err != nil {
			return err
		}
		if mode.IsRegular() {
			n, err := io.Copy(w, f)
			if err != nil {
				return err
			}
			// A detached Android editor fd can outlive its close callback.
			// Check the open file as part of this walk. This catches observable
			// changes while reading, not edits made after we move on.
			after, err := f.Stat()
			if err != nil {
				return err
			}
			if !os.SameFile(info, after) || n != info.Size() ||
				after.Size() != info.Size() || !after.ModTime().Equal(info.ModTime()) {
				return fmt.Errorf("file changed during backup: %s", name)
			}
		}
		return nil
	})
	if err != nil {
		return err
	}
	if err = w.Close(); err != nil {
		return err
	}
	return stream.Close()
}
