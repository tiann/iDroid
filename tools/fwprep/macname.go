// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/blacktop/go-plist"
)

// kCFStringEncodingUTF8, as scutil --set ComputerName records it.
const macNameEncoding = 0x08000100

// nameMac gives macOS the device's name in Android (device-name, which the app writes beside
// the root before every boot) as its computer name, where it has none: macOS then calls itself
// by its model, "MacBook Air". One set in System Settings, or by an earlier boot, stays.
func nameMac(root string) error {
	raw, err := os.ReadFile(filepath.Join(filepath.Dir(root), "device-name"))
	if os.IsNotExist(err) {
		return nil
	} else if err != nil {
		return err
	}
	name := strings.TrimSpace(string(raw))
	if name == "" || len(name) > 255 || !utf8.ValidString(name) || strings.ContainsFunc(name, unicode.IsControl) {
		return nil
	}
	path := filepath.Join(root, macSCPrefsRelPath)
	raw, err = os.ReadFile(path)
	if os.IsNotExist(err) {
		return nil // configd makes it on the first boot; the next one names the Mac
	} else if err != nil {
		return err
	}
	doc := map[string]any{}
	format, err := plist.Unmarshal(raw, &doc)
	if err != nil {
		return fmt.Errorf("read %s: %w", macSCPrefsRelPath, err)
	}
	// /System/System/ComputerName, the path of SCPreferencesSetComputerName.
	inner := doc
	for range 2 {
		next, ok := inner["System"].(map[string]any)
		if !ok {
			if _, there := inner["System"]; there {
				return fmt.Errorf("%s: System is not a dictionary", macSCPrefsRelPath)
			}
			next = map[string]any{}
			inner["System"] = next
		}
		inner = next
	}
	if old, _ := inner["ComputerName"].(string); old != "" {
		return nil
	}
	inner["ComputerName"] = name
	inner["ComputerNameEncoding"] = uint64(macNameEncoding)
	out, err := plist.Marshal(doc, format)
	if err != nil {
		return fmt.Errorf("marshal %s: %w", macSCPrefsRelPath, err)
	}
	st, err := os.Stat(path)
	if err != nil {
		return err
	}
	return writeFileAtomicMode(path, out, st.Mode().Perm())
}
