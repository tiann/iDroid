// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"errors"
	"flag"
	"os"
	"path/filepath"
)

// Exit 23 guarantees a mismatch was identified before attempting the
// exchange. Callers may discard only a fresh candidate on this outcome.
var errExchangeIdentity = errors.New("saved Data belongs to a different device identity")

func exchangeDataCmd(args []string) error {
	flags := flag.NewFlagSet("exchange-data", flag.ContinueOnError)
	var dir string
	flags.Func("root", "panel's offline guest root", func(value string) error {
		if dir != "" {
			return errors.New("supply -root only once")
		}
		dir = filepath.Clean(value)
		return nil
	})
	if err := flags.Parse(args); err != nil {
		return err
	}
	if flags.NArg() != 0 || filepath.Base(dir) != "root" {
		return errors.New("expected exchange-data -root DIR pointing to the panel's root directory")
	}
	if os.Getenv("FWPREP_PARENT") != "" {
		if err := endWithParent(); err != nil {
			return err
		}
	}
	return exchangeData(dir)
}
