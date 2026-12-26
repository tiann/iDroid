// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bufio"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"

	"idroid/tools/fwprep/internal/backup"
)

// The caller needs only an error category. Stderr may contain personal filenames.
func backupExitCode(err error) int {
	if errors.Is(err, backup.ErrFormatLimit) {
		return 20
	}
	if errors.Is(err, backup.ErrHardLink) {
		return 21
	}
	return 1
}

func backupCmd(args []string) error {
	if len(args) == 0 {
		return errors.New("expected backup export, verify or stage")
	}
	flags := flag.NewFlagSet("backup "+args[0], flag.ContinueOnError)
	root := flags.String("root", "", "offline guest root containing System and private/var")
	archive := flags.String("archive", "", "archive path")
	parent := flags.String("parent", "", "existing private staging parent outside guest root")
	limit := flags.Int64("max-bytes", 0, "maximum total file payload for verify or stage")
	if err := flags.Parse(args[1:]); err != nil {
		return err
	}
	if os.Getenv("FWPREP_PARENT") != "" {
		if err := endWithParent(); err != nil {
			return err
		}
	}
	if flags.NArg() != 0 || *archive == "" || *root == "" {
		return errors.New("expected -root and -archive")
	}
	switch args[0] {
	case "export":
		if *parent != "" || *limit != 0 {
			return errors.New("export takes neither -parent nor -max-bytes")
		}
	case "verify", "stage":
		if *limit <= 0 {
			return errors.New("supply a positive -max-bytes budget")
		}
		if (*parent != "") != (args[0] == "stage") {
			return errors.New("only stage requires -parent")
		}
	default:
		return errors.New("unknown backup action")
	}
	info, err := os.Stdin.Stat()
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeCharDevice != 0 {
		return errors.New("pipe the passphrase on stdin instead of typing it visibly")
	}
	return runBackup(args[0], *root, *archive, *parent, *limit, os.Stdin)
}

func outsideGuest(root, dir string) error {
	resolved := func(name string) (string, error) {
		path, err := filepath.Abs(name)
		if err != nil {
			return "", err
		}
		return filepath.EvalSymlinks(path)
	}
	base, err := resolved(root)
	if err != nil {
		return err
	}
	target, err := resolved(dir)
	if err != nil {
		return err
	}
	rel, err := filepath.Rel(base, target)
	if err != nil {
		return err
	}
	if filepath.IsLocal(rel) {
		return errors.New("backup output must be outside the guest root")
	}
	return nil
}

func runBackup(action, root, archive, parent string, limit int64, stdin io.Reader) error {
	// Use the same cleaned paths for containment checks and file operations.
	root, archive = filepath.Clean(root), filepath.Clean(archive)
	if parent != "" {
		parent = filepath.Clean(parent)
	}
	guest, err := os.OpenRoot(root)
	if err != nil {
		return err
	}
	defer guest.Close()
	build, err := firmwareBuild(guest.FS())
	if err != nil {
		return err
	}
	const maxLine = 4096
	// Keep bytes read ahead from the archive when stdin carries both.
	input := bufio.NewReaderSize(stdin, maxLine+1)
	raw, err := input.ReadSlice('\n')
	if len(raw) > maxLine {
		return errors.New("passphrase line too long")
	}
	if err != nil && err != io.EOF {
		return err
	}
	password := strings.TrimSuffix(strings.TrimSuffix(string(raw), "\n"), "\r")
	if password == "" {
		return errors.New("empty backup passphrase")
	}
	if action == "export" {
		if archive != "-" {
			if err := outsideGuest(root, filepath.Dir(archive)); err != nil {
				return err
			}
		}
		data, err := guest.OpenRoot("private/var")
		if err != nil {
			return err
		}
		defer data.Close()
		if archive == "-" {
			return backup.Export(os.Stdout, data, build, password)
		}
		f, err := os.OpenFile(archive, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			return err
		}
		err = backup.Export(f, data, build, password)
		if err == nil {
			err = f.Sync()
		}
		if err = errors.Join(err, f.Close()); err != nil {
			return errors.Join(err, os.Remove(archive))
		}
		return nil
	}
	var src io.Reader = input
	if archive != "-" {
		f, err := os.Open(archive)
		if err != nil {
			return err
		}
		defer f.Close()
		src = f
	}
	var stats backup.Stats
	if action == "stage" {
		if err := outsideGuest(root, parent); err != nil {
			return err
		}
		var dir string
		dir, stats, err = backup.Stage(src, parent, build, password, limit)
		if err == nil {
			if err := os.WriteFile(filepath.Join(dir, "build"), []byte(build), 0600); err != nil {
				return errors.Join(err, os.RemoveAll(dir))
			}
			fmt.Println("staged", dir)
		}
	} else {
		stats, err = backup.Verify(src, build, password, limit)
	}
	if err == nil {
		fmt.Printf("entries %d bytes %d\n", stats.Entries, stats.Bytes)
	}
	return err
}
