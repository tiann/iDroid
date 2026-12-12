// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"regexp"
	"time"

	"github.com/blacktop/go-plist"
)

// iOS 27.2.1 UserNotifications stores one keyed archive per app. Follow only
// the collection references. No classes are instantiated or actions executed.
type noticeArchive []any

func (a noticeArchive) get(ref any) any {
	id, ok := ref.(plist.UID)
	if !ok || id == 0 || uint64(id) >= uint64(len(a)) {
		return nil
	}
	return a[id]
}

func (a noticeArchive) fields(obj any) map[string]any {
	dict, _ := obj.(map[string]any)
	keys, hasKeys := dict["NS.keys"].([]any)
	vals, hasValues := dict["NS.objects"].([]any)
	if !hasKeys || !hasValues || len(keys) != len(vals) {
		return nil
	}
	fields := map[string]any{}
	for i, k := range keys {
		if name, ok := a.get(k).(string); ok {
			fields[name] = a.get(vals[i])
		}
	}
	return fields
}

func noticeRead(root *os.Root, path string) (noticeArchive, any, error) {
	// Skip pipes and links before opening an archive.
	fi, err := root.Lstat(path)
	if err != nil {
		return nil, nil, err
	}
	if !fi.Mode().IsRegular() {
		return nil, nil, errors.New("invalid notification archive")
	}
	f, err := root.Open(path)
	if err != nil {
		return nil, nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	const limit = 2 << 20
	if err != nil || !info.Mode().IsRegular() || info.Size() > limit {
		return nil, nil, errors.New("invalid notification archive")
	}
	raw, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil || len(raw) > limit {
		return nil, nil, errors.New("notification read failed")
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return nil, nil, errors.New("invalid notification data")
	}
	top, _ := doc["$top"].(map[string]any)
	objects, _ := doc["$objects"].([]any)
	a := noticeArchive(objects)
	if doc["$archiver"] != "NSKeyedArchiver" || len(a) == 0 {
		return nil, nil, errors.New("unknown notification format")
	}
	return a, a.get(top["root"]), nil
}

var noticeBundle = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{1,190}$`)
var noticeFolder = regexp.MustCompile(`^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$`)

// 同一个重复提醒会复用请求 ID。用投递记录的日期区分各次提醒，
// 不使用归档序号或文件时间，否则重写文件就可能重发旧通知。
func noticeDate(fields map[string]any) string {
	for _, key := range []string{"AppNotificationDeliveryDate", "AppNotificationCreationDate"} {
		date := fields[key]
		if obj, ok := date.(map[string]any); ok {
			date = obj["NS.time"] // NSDate in an NSKeyedArchiver
		}
		switch value := date.(type) {
		case float64, int64, uint64:
			return fmt.Sprint(value)
		case time.Time:
			return value.UTC().Format(time.RFC3339Nano)
		}
	}
	return ""
}

// Only the app ID and an opaque deduplication key cross into Android.
func noticeKey(bundle string, fields map[string]any) string {
	if !noticeBundle.MatchString(bundle) || fields["ShouldPresentAlert"] != true ||
		fields["ScreenCaptureProhibited"] == true || fields["ContainsOneTimePasscode"] == true {
		return ""
	}
	if behavior, ok := fields["EventBehavior"].(map[string]any); ok {
		if v := behavior["interruptionSuppression"]; v != nil && v != int64(0) && v != uint64(0) {
			return ""
		}
	}
	id, ok := fields["AppNotificationIdentifier"].(string)
	if !ok || id == "" {
		return ""
	}
	if date := noticeDate(fields); date != "" {
		id += "\x00" + date
	}
	sum := sha256.Sum256([]byte(bundle + "\x00" + id))
	return fmt.Sprintf("%x", sum[:16])
}

func noticesCmd(args []string) error {
	if len(args) != 1 {
		return errors.New("notices needs the guest UserNotifications directory")
	}
	root, err := os.OpenRoot(args[0])
	if err != nil {
		return err
	}
	defer root.Close()
	lib, top, err := noticeRead(root, "Library.plist")
	if err != nil {
		return err
	}
	folders := lib.fields(top)
	if folders == nil {
		return errors.New("invalid notification library")
	}
	return writeNotices(root, folders, os.Stdout)
}

func deliveredNotices(root *os.Root, folder string) (noticeArchive, []any, error) {
	info, err := root.Lstat(folder)
	if err != nil {
		return nil, nil, err
	}
	if !info.IsDir() {
		return nil, nil, errors.New("invalid notification directory")
	}
	a, list, err := noticeRead(root, folder+"/DeliveredNotifications.plist")
	if err != nil {
		return nil, nil, err
	}
	array, _ := list.(map[string]any)
	refs, ok := array["NS.objects"].([]any)
	if !ok {
		return nil, nil, errors.New("invalid notification list")
	}
	return a, refs, nil
}

func writeNotices(root *os.Root, folders map[string]any, out io.Writer) error {
	for bundle, v := range folders {
		folder, ok := v.(string)
		if !ok || !noticeFolder.MatchString(folder) || !noticeBundle.MatchString(bundle) {
			continue
		}
		a, refs, err := deliveredNotices(root, folder)
		if err != nil {
			// 没有投递文件与文件暂时无法解码要区分，其他应用仍可正常更新。
			if !errors.Is(err, os.ErrNotExist) {
				if _, err := fmt.Fprintf(out, "%s ?\n", bundle); err != nil {
					return err
				}
			}
			continue
		}
		for _, ref := range refs {
			if hash := noticeKey(bundle, a.fields(a.get(ref))); hash != "" {
				if _, err := fmt.Fprintf(out, "%s %s\n", bundle, hash); err != nil {
					return err
				}
			}
		}
	}
	return nil
}
