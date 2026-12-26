// SPDX-License-Identifier: GPL-3.0-or-later

package backup

import (
	"archive/tar"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"slices"
	"strings"
	"time"

	"filippo.io/age"
	"golang.org/x/sys/unix"
)

// Limits include sparse file expansion. The caller chooses a byte budget
// according to the space available for staging.
const (
	maxEntries = 1_000_000
	maxNames   = 128 << 20
)

// Enforce the same format budget on both sides, before writing or
// consuming the entry. The manifest is outside the Data tree.
type memberBudget struct{ entries, names int }

var ErrFormatLimit = errors.New("backup exceeds archive limits")
var ErrHardLink = errors.New("restore destination does not permit hard links")

func (b *memberBudget) add(name string) error {
	if b.entries >= maxEntries || len(name) > maxNames-b.names || len(name) > 4095 || !fs.ValidPath(name) {
		return ErrFormatLimit
	}
	b.entries++
	b.names += len(name)
	return nil
}

type Stats struct {
	Entries int
	Bytes   int64
}

// Verify consumes the entire authenticated stream without writing files.
func Verify(src io.Reader, build, password string, limit int64) (Stats, error) {
	return readArchive(src, build, password, limit, nil)
}

// Stage returns a new private directory containing data/. The caller owns
// the result only on success. Never merge an archive into a bootable tree.
func Stage(src io.Reader, parent, build, password string, limit int64) (string, Stats, error) {
	dir, err := os.MkdirTemp(parent, ".idroid-restore-")
	if err != nil {
		return "", Stats{}, err
	}
	root, err := os.OpenRoot(dir)
	var stats Stats
	if err == nil {
		stats, err = readArchive(src, build, password, limit, root)
		err = errors.Join(err, root.Close())
	}
	if err != nil {
		return "", Stats{}, errors.Join(err, os.RemoveAll(dir))
	}
	return dir, stats, nil
}

type dirMeta struct {
	name     string
	modified time.Time
}

func readArchive(src io.Reader, build, password string, limit int64, root *os.Root) (Stats, error) {
	var stats Stats
	id, err := age.NewScryptIdentity(password)
	if err != nil {
		return stats, err
	}
	id.SetMaxWorkFactor(18) // bound memory to the writer's scrypt parameters
	stream, err := age.Decrypt(src, id)
	if err != nil {
		return stats, err
	}
	r := tar.NewReader(stream)
	first, err := r.Next()
	if err != nil {
		return stats, err
	}
	if first.Name != manifest || first.Typeflag != tar.TypeReg || first.Size < 1 || first.Size > 128 {
		return stats, errors.New("invalid backup manifest")
	}
	version, err := io.ReadAll(r)
	if err != nil {
		return stats, err
	}
	if string(version) != build {
		return stats, errors.New("backup firmware build mismatch")
	}

	// Require parents before children, including during verification. Guest
	// symlinks may be absolute, but never serve as extraction paths.
	seen := make(map[string]byte)
	var dirs []dirMeta
	var budget memberBudget
	for {
		h, err := r.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return stats, err
		}
		if err := budget.add(h.Name); err != nil {
			return stats, err
		}
		if h.Size < 0 || h.Size > limit-stats.Bytes {
			return stats, errors.New("backup exceeds restore limits")
		}
		if seen[h.Name] != 0 ||
			(h.Name == "data" && h.Typeflag != tar.TypeDir) || (h.Name != "data" && seen[path.Dir(h.Name)] != tar.TypeDir) {
			return stats, fmt.Errorf("invalid backup path %q", h.Name)
		}
		if h.Typeflag != tar.TypeReg && h.Size != 0 {
			return stats, errors.New("unexpected payload on non-file")
		}
		attrs, err := attributes(h)
		if err != nil {
			return stats, err
		}
		switch h.Typeflag {
		case tar.TypeDir, tar.TypeReg:
		case tar.TypeSymlink:
			if h.Linkname == "" || len(h.Linkname) > 4095 {
				return stats, errors.New("invalid guest symlink")
			}
		case tar.TypeLink:
			if prev := seen[h.Linkname]; prev != tar.TypeReg && prev != tar.TypeSymlink {
				return stats, errors.New("hard link must refer to an earlier file or symlink")
			}
		default:
			return stats, errors.New("unsupported backup entry")
		}
		// PAX paths can share storage with the whole extended header, including
		// large attributes. Retain only the name in seen and dirs.
		if _, ok := h.PAXRecords["path"]; ok {
			h.Name = strings.Clone(h.Name)
		}
		seen[h.Name] = h.Typeflag
		stats.Entries++
		stats.Bytes += h.Size
		if root == nil {
			if _, err = io.Copy(io.Discard, r); err != nil {
				return stats, err
			}
			continue
		}
		switch h.Typeflag {
		case tar.TypeSymlink:
			err = root.Symlink(h.Linkname, h.Name)
		case tar.TypeLink:
			err = stageHardLink(root, h.Linkname, h.Name)
		case tar.TypeDir:
			if err = root.Mkdir(h.Name, 0700); err == nil {
				err = writeEntry(root, h, r, attrs)
				dirs = append(dirs, dirMeta{h.Name, h.ModTime})
			}
		case tar.TypeReg:
			err = writeEntry(root, h, r, attrs)
		}
		if err != nil {
			return stats, fmt.Errorf("stage %q: %w", h.Name, err)
		}
	}
	if len(seen) == 0 {
		return stats, errors.New("missing Data volume")
	}
	// tar stops at its zero blocks. Require age's authenticated EOF as well.
	var tail [1]byte
	if n, err := io.ReadFull(stream, tail[:]); n != 0 || err != io.EOF {
		return stats, errors.New("unexpected or unauthenticated backup tail")
	}
	// Children change directory mtimes. Finish parents last.
	for _, d := range slices.Backward(dirs) {
		if err := root.Chtimes(d.name, d.modified, d.modified); err != nil {
			return stats, err
		}
	}
	return stats, nil
}

func stageHardLink(root *os.Root, target, name string) error {
	err := root.Link(target, name)
	if errors.Is(err, fs.ErrPermission) || errors.Is(err, unix.EOPNOTSUPP) {
		// Do not substitute a copy: guest writes must still reach both names.
		return fmt.Errorf("%w: %w", ErrHardLink, err)
	}
	return err
}

func attributes(h *tar.Header) (map[string]string, error) {
	var attrs map[string]string
	for record, value := range h.PAXRecords {
		key, plain := strings.CutPrefix(record, xattrPrefix)
		if !plain {
			raw, ok := strings.CutPrefix(record, encodedXattrPrefix)
			if !ok {
				continue
			}
			decoded, err := base64.RawStdEncoding.DecodeString(raw)
			key = string(decoded)
			if err != nil || attributeRecord(key) != record {
				return nil, errors.New("invalid encoded attribute name")
			}
		}
		if !strings.HasPrefix(key, "user.") || len(key) <= 5 || len(key) > 255 ||
			strings.IndexByte(key, 0) >= 0 || len(value) > 65536 ||
			(h.Typeflag != tar.TypeReg && h.Typeflag != tar.TypeDir) {
			return nil, errors.New("invalid guest attribute")
		}
		if attrs == nil {
			attrs = make(map[string]string)
		}
		attrs[key] = value
	}
	return attrs, nil
}

func writeEntry(root *os.Root, h *tar.Header, r io.Reader, attrs map[string]string) (err error) {
	var f *os.File
	if h.Typeflag == tar.TypeDir {
		f, err = root.Open(h.Name)
	} else {
		f, err = root.OpenFile(h.Name, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	}
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, f.Close()) }()
	mode := h.FileInfo().Mode().Perm()
	if h.Typeflag == tar.TypeDir {
		// Use the open directory (not fchmodat2 on Android) and keep it traversable.
		mode |= 0700 | h.FileInfo().Mode()&os.ModeSticky
	} else {
		if _, err = io.Copy(f, r); err != nil {
			return err
		}
		if err = root.Chtimes(h.Name, h.ModTime, h.ModTime); err != nil {
			return err
		}
	}
	// Setting user attributes requires write permission even on an already-open fd.
	for k, v := range attrs {
		if err = unix.Fsetxattr(int(f.Fd()), k, []byte(v), 0); err != nil {
			return err
		}
	}
	return f.Chmod(mode)
}
