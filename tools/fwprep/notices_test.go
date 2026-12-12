// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestDeliveredNotice(t *testing.T) {
	const folder = "AA234567-0123-4567-89AB-123456789012"
	const bundle = "org.example.local"
	dir := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir, folder), 0700); err != nil {
		t.Fatal(err)
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	// Synthetic keyed archive, including null and out-of-range references.
	u := func(i int) plist.UID { return plist.UID(i) }
	data := map[string]any{
		"$archiver": "NSKeyedArchiver",
		"$top":      map[string]any{"root": u(1)},
		"$objects": []any{"$null", map[string]any{"NS.objects": []any{u(2), u(0), u(900)}},
			map[string]any{"NS.keys": []any{u(3), u(4), u(5)}, "NS.objects": []any{u(6), u(7), u(8)}},
			"AppNotificationIdentifier", "ShouldPresentAlert", "AppNotificationMessage", "sample-id", true, "content-only"},
	}
	buf, err := plist.Marshal(data, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, folder, "DeliveredNotifications.plist"), buf, 0600); err != nil {
		t.Fatal(err)
	}
	var got bytes.Buffer
	err = writeNotices(root, map[string]any{bundle: folder, "x\nextra": folder, "org.malformed": "../" + folder}, &got)
	parts := strings.Fields(got.String())
	if err != nil || len(parts) != 2 || parts[0] != bundle || len(parts[1]) != 32 ||
		strings.Contains(got.String(), "content-only") || strings.Contains(got.String(), "sample-id") {
		t.Fatalf("unexpected result %q %v", got.String(), err)
	}
}

func TestNoticeKeys(t *testing.T) {
	fields := map[string]any{"ShouldPresentAlert": true, "AppNotificationIdentifier": "id"}
	key := noticeKey("org.example.one", fields)
	if key == "" || key != noticeKey("org.example.one", fields) || key == noticeKey("org.example.two", fields) {
		t.Fatal("expected a stable key scoped to one app")
	}
	fields["AppNotificationIdentifier"] = "new"
	if key == noticeKey("org.example.one", fields) {
		t.Fatal("new notification kept the old key")
	}
}

func TestRepeatedDeliveryAndUnreadableSource(t *testing.T) {
	const clock = "AA234567-0123-4567-89AB-123456789012"
	const other = "BB234567-0123-4567-89AB-123456789012"
	dir := t.TempDir()
	for _, name := range []string{clock, other} {
		if err := os.Mkdir(filepath.Join(dir, name), 0700); err != nil {
			t.Fatal(err)
		}
	}
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	u := func(i int) plist.UID { return plist.UID(i) }
	record := func(date int) map[string]any {
		return map[string]any{"NS.keys": []any{u(4), u(5), u(6)}, "NS.objects": []any{u(7), u(8), u(date)}}
	}
	// Two deliveries of one request, with NSDate values in the keyed archive.
	data := map[string]any{
		"$archiver": "NSKeyedArchiver",
		"$top":      map[string]any{"root": u(1)},
		"$objects": []any{"$null", map[string]any{"NS.objects": []any{u(2), u(3)}}, record(9), record(10),
			"AppNotificationIdentifier", "ShouldPresentAlert", "AppNotificationCreationDate", "reused-id", true,
			map[string]any{"NS.time": 1001.125}, map[string]any{"NS.time": 1001.25}},
	}
	buf, err := plist.Marshal(data, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	write := func(folder string, b []byte) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, folder, "DeliveredNotifications.plist"), b, 0600); err != nil {
			t.Fatal(err)
		}
	}
	write(clock, buf)
	folders := map[string]any{"org.clock": clock, "org.other": other}
	snapshot := func() []string {
		t.Helper()
		var out bytes.Buffer
		if err := writeNotices(root, folders, &out); err != nil {
			t.Fatal(err)
		}
		if strings.Contains(out.String(), "reused-id") || strings.Contains(out.String(), "1001.") {
			t.Fatal("identifier or date leaked")
		}
		return strings.Fields(out.String())
	}
	first := snapshot()
	if len(first) != 4 || first[0] != "org.clock" || first[2] != "org.clock" || first[1] == first[3] {
		t.Fatalf("repeated request lost an occurrence: %v", first)
	}
	for _, broken := range [][]byte{[]byte("invalid"), make([]byte, 2<<20+1)} {
		write(other, broken)
		s := strings.Join(snapshot(), " ")
		if !strings.Contains(s, "org.other ?") || !strings.Contains(s, strings.Join(first, " ")) {
			t.Fatalf("unreadable source did not stay isolated: %s", s)
		}
	}
	data["$objects"] = []any{"$null", map[string]any{"NS.objects": []any{}}}
	empty, err := plist.Marshal(data, plist.BinaryFormat)
	if err != nil {
		t.Fatal(err)
	}
	write(other, empty)
	if strings.Join(snapshot(), " ") != strings.Join(first, " ") {
		t.Fatal("a valid empty source should clear its old state")
	}
}

func TestNoticePrivacy(t *testing.T) {
	for _, filter := range []map[string]any{
		{"ShouldPresentAlert": false}, {"ScreenCaptureProhibited": true}, {"ContainsOneTimePasscode": true},
		{"EventBehavior": map[string]any{"interruptionSuppression": uint64(1)}}, {"AppNotificationIdentifier": ""},
	} {
		row := map[string]any{"ShouldPresentAlert": true, "AppNotificationIdentifier": "fixture"}
		for k, v := range filter {
			row[k] = v
		}
		if noticeKey("org.example.local", row) != "" {
			t.Errorf("not filtered: %v", filter)
		}
	}
}
