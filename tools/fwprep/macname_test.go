// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestNameMac(t *testing.T) {
	read := func(path string) map[string]any {
		t.Helper()
		raw, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		doc := map[string]any{}
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		return doc
	}
	named := func(doc map[string]any) any {
		outer, _ := doc["System"].(map[string]any)
		inner, _ := outer["System"].(map[string]any)
		return inner["ComputerName"]
	}
	root, path := macNetFixture(t, map[string]any{"ConfigMethod": "DHCP"}, nil)
	file := filepath.Join(filepath.Dir(root), "device-name")
	before, _ := os.ReadFile(path)
	same := func(why string) {
		t.Helper()
		if err := nameMac(root); err != nil {
			t.Fatal(err)
		}
		if now, _ := os.ReadFile(path); !bytes.Equal(now, before) {
			t.Fatalf("%s changed the preferences", why)
		}
	}
	same("no device-name")
	for _, bad := range []string{"", " \n", "a\x00b", "\xff"} {
		if err := os.WriteFile(file, []byte(bad), 0o600); err != nil {
			t.Fatal(err)
		}
		same("a name that is none")
	}
	services := read(path)["NetworkServices"]
	if err := os.WriteFile(file, []byte("小米平板 9 Pro Max\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := nameMac(root); err != nil {
		t.Fatal(err)
	}
	doc := read(path)
	if got := named(doc); got != "小米平板 9 Pro Max" {
		t.Fatalf("name %v", got)
	}
	if !reflect.DeepEqual(doc["NetworkServices"], services) {
		t.Fatal("the network services changed")
	}
	// A later boot, with another name in Android, keeps what macOS has.
	before, _ = os.ReadFile(path)
	if err := os.WriteFile(file, []byte("Other"), 0o600); err != nil {
		t.Fatal(err)
	}
	same("a Mac with a name")
	// Before the first boot there is no file, and none is made.
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := nameMac(root); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatal("made the preferences")
	}
}
