// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/blacktop/go-plist"
)

func buildTestArm32MachO(cpuSub uint32, sdk uint32, cryptID uint32) []byte {
	// 28-byte header + LC_VERSION_MIN_IPHONEOS (16) + LC_ENCRYPTION_INFO (20)
	cmds := make([]byte, 36)
	binary.LittleEndian.PutUint32(cmds[0:4], lcVersionMinIOS)
	binary.LittleEndian.PutUint32(cmds[4:8], 16)
	binary.LittleEndian.PutUint32(cmds[8:12], 0x00070000)
	binary.LittleEndian.PutUint32(cmds[12:16], sdk)
	binary.LittleEndian.PutUint32(cmds[16:20], lcEncryptionInfo)
	binary.LittleEndian.PutUint32(cmds[20:24], 20)
	binary.LittleEndian.PutUint32(cmds[24:28], 0x4000)
	binary.LittleEndian.PutUint32(cmds[28:32], 0x1000)
	binary.LittleEndian.PutUint32(cmds[32:36], cryptID)

	buf := make([]byte, 28+len(cmds)+64)
	binary.LittleEndian.PutUint32(buf[0:4], machoMagic32)
	binary.LittleEndian.PutUint32(buf[4:8], cpuTypeARM)
	binary.LittleEndian.PutUint32(buf[8:12], cpuSub)
	binary.LittleEndian.PutUint32(buf[12:16], mhExecute)
	binary.LittleEndian.PutUint32(buf[16:20], 2)
	binary.LittleEndian.PutUint32(buf[20:24], uint32(len(cmds)))
	copy(buf[28:], cmds)
	return buf
}

func buildTestLauncherArm64(withSig bool) []byte {
	// 32-byte header + LC_BUILD_VERSION (24) + LC_SEGMENT_64(__TEXT + 2 sections: 72+160=232)
	// + optional LC_SEGMENT_64(__LINKEDIT: 72) + LC_CODE_SIGNATURE (16)
	ncmds := uint32(2)
	cmdSize := 24 + 232
	if withSig {
		ncmds += 2
		cmdSize += 72 + 16
	}
	payloadStart := 32 + cmdSize
	shim := []byte(lc32ShimMarker + "\x00")
	stand := []byte(lc32StandaloneMarker + "\x00")
	shimOff := uint32(payloadStart)
	standOff := uint32(payloadStart + len(shim))
	sigOff := uint32(alignUp(uint64(standOff)+uint64(len(stand)), 16))
	sigSize := uint32(0)
	if withSig {
		sigSize = 32
	}
	total := int(sigOff + sigSize)
	buf := make([]byte, total)

	binary.LittleEndian.PutUint32(buf[0:4], machoMagic64)
	binary.LittleEndian.PutUint32(buf[4:8], cpuTypeARM64)
	binary.LittleEndian.PutUint32(buf[8:12], 0)
	binary.LittleEndian.PutUint32(buf[12:16], mhExecute)
	binary.LittleEndian.PutUint32(buf[16:20], ncmds)
	binary.LittleEndian.PutUint32(buf[20:24], uint32(cmdSize))

	off := 32
	// LC_BUILD_VERSION
	binary.LittleEndian.PutUint32(buf[off:off+4], lcBuildVersion)
	binary.LittleEndian.PutUint32(buf[off+4:off+8], 24)
	binary.LittleEndian.PutUint32(buf[off+8:off+12], platformIOS)
	binary.LittleEndian.PutUint32(buf[off+12:off+16], 0x000F0000) // minos 15.0
	binary.LittleEndian.PutUint32(buf[off+16:off+20], 0x00100500) // sdk 16.5
	off += 24

	// LC_SEGMENT_64 __TEXT with __lc32shim and __lc32standalone
	binary.LittleEndian.PutUint32(buf[off:off+4], lcSegment64)
	binary.LittleEndian.PutUint32(buf[off+4:off+8], 232)
	copy(buf[off+8:off+24], "__TEXT")
	binary.LittleEndian.PutUint32(buf[off+64:off+68], 2)
	s0 := off + 72
	copy(buf[s0:s0+16], "__lc32shim")
	copy(buf[s0+16:s0+32], "__TEXT")
	binary.LittleEndian.PutUint64(buf[s0+40:s0+48], uint64(len(shim)))
	binary.LittleEndian.PutUint32(buf[s0+48:s0+52], shimOff)
	s1 := s0 + 80
	copy(buf[s1:s1+16], "__lc32standalone")
	copy(buf[s1+16:s1+32], "__TEXT")
	binary.LittleEndian.PutUint64(buf[s1+40:s1+48], uint64(len(stand)))
	binary.LittleEndian.PutUint32(buf[s1+48:s1+52], standOff)
	off += 232

	if withSig {
		// LC_SEGMENT_64 __LINKEDIT
		binary.LittleEndian.PutUint32(buf[off:off+4], lcSegment64)
		binary.LittleEndian.PutUint32(buf[off+4:off+8], 72)
		copy(buf[off+8:off+24], "__LINKEDIT")
		binary.LittleEndian.PutUint64(buf[off+32:off+40], lc32PageSize)
		binary.LittleEndian.PutUint64(buf[off+40:off+48], uint64(sigOff))
		binary.LittleEndian.PutUint64(buf[off+48:off+56], uint64(sigSize))
		off += 72
		// LC_CODE_SIGNATURE
		binary.LittleEndian.PutUint32(buf[off:off+4], lcCodeSignature)
		binary.LittleEndian.PutUint32(buf[off+4:off+8], 16)
		binary.LittleEndian.PutUint32(buf[off+8:off+12], sigOff)
		binary.LittleEndian.PutUint32(buf[off+12:off+16], sigSize)
	}
	copy(buf[shimOff:], shim)
	copy(buf[standOff:], stand)
	return buf
}

func buildTestFat(entries []struct {
	cpu, sub, align uint32
	data            []byte
}) []byte {
	hdr := uint64(8) + uint64(len(entries))*20
	cur := hdr
	offs := make([]uint64, len(entries))
	for i, e := range entries {
		cur = alignUp(cur, 1<<e.align)
		offs[i] = cur
		cur += uint64(len(e.data))
	}
	out := make([]byte, cur)
	binary.BigEndian.PutUint32(out[0:4], fatMagicBE)
	binary.BigEndian.PutUint32(out[4:8], uint32(len(entries)))
	for i, e := range entries {
		ent := out[8+i*20 : 8+(i+1)*20]
		binary.BigEndian.PutUint32(ent[0:4], e.cpu)
		binary.BigEndian.PutUint32(ent[4:8], e.sub)
		binary.BigEndian.PutUint32(ent[8:12], uint32(offs[i]))
		binary.BigEndian.PutUint32(ent[12:16], uint32(len(e.data)))
		binary.BigEndian.PutUint32(ent[16:20], e.align)
		copy(out[offs[i]:], e.data)
	}
	return out
}

func writeTestPlist(t *testing.T, p string, dict map[string]any, format int) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(p), 0755); err != nil {
		t.Fatal(err)
	}
	b, err := plist.Marshal(dict, format)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, b, 0644); err != nil {
		t.Fatal(err)
	}
}

func makeRuntimeFixture(t *testing.T) string {
	t.Helper()
	rt := filepath.Join(t.TempDir(), "LiveExec32.app")
	writeTestPlist(t, filepath.Join(rt, "Info.plist"), map[string]any{
		"CFBundleExecutable": "LiveExec32",
		"MinimumOSVersion":   "15.0",
	}, plist.XMLFormat)
	if err := os.WriteFile(filepath.Join(rt, "LiveExec32"), buildTestLauncherArm64(true), 0755); err != nil {
		t.Fatal(err)
	}
	fw := filepath.Join(rt, "Frameworks", "LiveExec32Shared.framework", "LiveExec32Shared")
	if err := os.MkdirAll(filepath.Dir(fw), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(fw, []byte("shared"), 0755); err != nil {
		t.Fatal(err)
	}
	dyld := filepath.Join(rt, "RootFS", "usr", "lib", "dyld")
	libSystem := filepath.Join(rt, "RootFS", "usr", "lib", "libSystem.B.dylib")
	libStdCpp := filepath.Join(rt, "RootFS", "usr", "lib", "libstdc++.6.dylib")
	lc32 := filepath.Join(rt, "RootFS", "System", "Library", "Frameworks", "LC32.framework", "LC32")
	for _, f := range []string{dyld, libSystem, libStdCpp, lc32} {
		if err := os.MkdirAll(filepath.Dir(f), 0755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(f, []byte("bin"), 0755); err != nil {
			t.Fatal(err)
		}
	}
	helpUI := filepath.Join(rt, "Frameworks", "LC32HelpUI.framework", "LC32HelpUI")
	if err := os.MkdirAll(filepath.Dir(helpUI), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(helpUI, []byte("helpui"), 0755); err != nil {
		t.Fatal(err)
	}
	return rt
}

func zipRuntimeFixture(t *testing.T, rtDir string, outZip string, badEntry string) {
	t.Helper()
	f, err := os.Create(outZip)
	if err != nil {
		t.Fatal(err)
	}
	zw := zip.NewWriter(f)
	if badEntry != "" {
		w, _ := zw.Create(badEntry)
		_, _ = w.Write([]byte("evil"))
	}
	err = filepath.Walk(rtDir, func(p string, info os.FileInfo, err error) error {
		if err != nil || info.IsDir() {
			return err
		}
		rel, _ := filepath.Rel(rtDir, p)
		hdr, err := zip.FileInfoHeader(info)
		if err != nil {
			return err
		}
		hdr.Name = "Payload/LiveExec32.app/" + filepath.ToSlash(rel)
		w, err := zw.CreateHeader(hdr)
		if err != nil {
			return err
		}
		b, err := os.ReadFile(p)
		if err != nil {
			return err
		}
		_, err = w.Write(b)
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestLiveExec32Unpack(t *testing.T) {
	rt := makeRuntimeFixture(t)
	dlDir := t.TempDir()
	ipa := filepath.Join(dlDir, "rt.ipa")
	zipRuntimeFixture(t, rt, ipa, "")
	dest := filepath.Join(t.TempDir(), "LiveExec32.app")
	inputs := []liveExec32Input{{name: "rt.ipa", size: 1, sha256: "0000000000000000000000000000000000000000000000000000000000000000", url: "https://example.invalid/rt.ipa"}}

	if err := liveExec32Unpack(dlDir, dest, inputs, false); err == nil {
		t.Fatal("expected SHA-256 verification failure")
	}
	if err := liveExec32Unpack(dlDir, dest, inputs, true); err != nil {
		t.Fatalf("unpack failed: %v", err)
	}
	if _, _, err := validateLiveExec32Runtime(dest); err != nil {
		t.Fatalf("unpacked runtime invalid: %v", err)
	}

	evil := filepath.Join(dlDir, "evil.ipa")
	zipRuntimeFixture(t, rt, evil, "Payload/LiveExec32.app/../../escape")
	if err := liveExec32Unpack(dlDir, filepath.Join(t.TempDir(), "out.app"), []liveExec32Input{{name: "evil.ipa"}}, true); err == nil {
		t.Fatal("expected path traversal rejection")
	}
}

func TestLiveExec32PrepareThinArm32(t *testing.T) {
	rt := makeRuntimeFixture(t)
	app := filepath.Join(t.TempDir(), "Game.app")
	writeTestPlist(t, filepath.Join(app, "Info.plist"), map[string]any{
		"CFBundleIdentifier":           "com.example.game32",
		"CFBundleExecutable":           "Game",
		"MinimumOSVersion":             "6.0",
		"LSMinimumSystemVersion":       "6.0",
		"UISupportedDevices":           []string{"iPhone5,1"},
		"UIRequiredDeviceCapabilities": []string{"armv7", "opengles-2"},
	}, plist.XMLFormat)
	arm32 := buildTestArm32MachO(cpuSubArmV7, 0x00070100, 0)
	if err := os.WriteFile(filepath.Join(app, "Game"), arm32, 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(app, "_CodeSignature"), 0755); err != nil {
		t.Fatal(err)
	}
	status, detail, err := liveExec32Prepare(rt, app)
	if err != nil || status != "prepared" || detail != "com.example.game32" {
		t.Fatalf("unexpected result: status=%q detail=%q err=%v", status, detail, err)
	}
	outBytes, slices, err := readMachOFile(filepath.Join(app, "Game"))
	if err != nil {
		t.Fatalf("read prepared binary: %v", err)
	}
	if len(slices) != 2 || slices[0].cpuType != cpuTypeARM64 || slices[0].sdk != 0x00070100 {
		t.Fatalf("unexpected slices: %+v", slices)
	}
	if !bytes.Equal(outBytes[slices[1].offset:slices[1].offset+slices[1].size], arm32) {
		t.Fatal("ARM32 slice was modified")
	}
	if _, err := os.Lstat(filepath.Join(app, "_CodeSignature")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("stale _CodeSignature was not removed")
	}
	if _, err := os.Lstat(filepath.Join(app, "RootFS", "usr", "lib", "dyld")); err != nil {
		t.Fatal("RootFS was not copied")
	}
	if _, err := os.Lstat(filepath.Join(app, "Frameworks", "LC32HelpUI.framework")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("LC32HelpUI.framework should not be copied into standalone prepared app")
	}
	updated, err := readPlistDict(filepath.Join(app, "Info.plist"))
	if err != nil {
		t.Fatal(err)
	}
	if updated["MinimumOSVersion"] != "15.0" {
		t.Fatalf("MinimumOSVersion=%v, want 15.0", updated["MinimumOSVersion"])
	}
	if updated["LSMinimumSystemVersion"] != "15.0" {
		t.Fatalf("LSMinimumSystemVersion=%v, want 15.0", updated["LSMinimumSystemVersion"])
	}
	if _, exists := updated["UISupportedDevices"]; exists {
		t.Fatalf("UISupportedDevices should be removed, got %v", updated["UISupportedDevices"])
	}
}

func TestLiveExec32PrepareFatArm32AndDictCaps(t *testing.T) {
	rt := makeRuntimeFixture(t)
	app := filepath.Join(t.TempDir(), "FatGame.app")
	writeTestPlist(t, filepath.Join(app, "Info.plist"), map[string]any{
		"CFBundleIdentifier":           "com.example.fat32",
		"CFBundleExecutable":           "FatGame",
		"UIRequiredDeviceCapabilities": map[string]any{"armv7": true, "accelerometer": true},
	}, plist.XMLFormat)
	s7 := buildTestArm32MachO(cpuSubArmV7, 0x00060100, 0)
	s7s := buildTestArm32MachO(cpuSubArmV7S, 0x00080200, 0)
	fat := buildTestFat([]struct {
		cpu, sub, align uint32
		data            []byte
	}{
		{cpuTypeARM, cpuSubArmV7, 12, s7},
		{cpuTypeARM, cpuSubArmV7S, 12, s7s},
	})
	if err := os.WriteFile(filepath.Join(app, "FatGame"), fat, 0755); err != nil {
		t.Fatal(err)
	}
	status, _, err := liveExec32Prepare(rt, app)
	if err != nil || status != "prepared" {
		t.Fatalf("unexpected: %q %v", status, err)
	}
	_, slices, err := readMachOFile(filepath.Join(app, "FatGame"))
	if err != nil || len(slices) != 3 || slices[0].sdk != 0x00080200 {
		t.Fatalf("expected 3 slices with armv7s SDK 8.2, got %+v err=%v", slices, err)
	}
}

func TestLiveExec32PrepareSkipsEncryptedAndCollisions(t *testing.T) {
	rt := makeRuntimeFixture(t)

	// Native arm64 skipped
	native := filepath.Join(t.TempDir(), "Native.app")
	writeTestPlist(t, filepath.Join(native, "Info.plist"), map[string]any{
		"CFBundleIdentifier": "com.example.native",
		"CFBundleExecutable": "Native",
	}, plist.XMLFormat)
	if err := os.WriteFile(filepath.Join(native, "Native"), buildTestLauncherArm64(false), 0755); err != nil {
		t.Fatal(err)
	}
	if status, detail, err := liveExec32Prepare(rt, native); err != nil || status != "skipped" || detail != "native" {
		t.Fatalf("native app not skipped: %q %q %v", status, detail, err)
	}

	// Encrypted rejected
	enc := filepath.Join(t.TempDir(), "Enc.app")
	writeTestPlist(t, filepath.Join(enc, "Info.plist"), map[string]any{
		"CFBundleIdentifier": "com.example.enc",
		"CFBundleExecutable": "Enc",
	}, plist.XMLFormat)
	if err := os.WriteFile(filepath.Join(enc, "Enc"), buildTestArm32MachO(cpuSubArmV7, 0x00070000, 1), 0755); err != nil {
		t.Fatal(err)
	}
	if _, _, err := liveExec32Prepare(rt, enc); !errors.Is(err, errLC32Encrypted) {
		t.Fatalf("expected errLC32Encrypted, got %v", err)
	}

	// Framework collision rejected
	col := filepath.Join(t.TempDir(), "Col.app")
	writeTestPlist(t, filepath.Join(col, "Info.plist"), map[string]any{
		"CFBundleIdentifier": "com.example.col",
		"CFBundleExecutable": "Col",
	}, plist.XMLFormat)
	if err := os.WriteFile(filepath.Join(col, "Col"), buildTestArm32MachO(cpuSubArmV7, 0x00070000, 0), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(col, "Frameworks", "LiveExec32Shared.framework"), 0755); err != nil {
		t.Fatal(err)
	}
	if _, _, err := liveExec32Prepare(rt, col); err == nil {
		t.Fatal("expected framework collision error")
	}
}

func buildTestImg3(payload []byte, encrypted bool) []byte {
	var tags bytes.Buffer
	writeTag := func(magic string, body []byte) {
		pad := (4 - (len(body) % 4)) % 4
		tagSize := uint32(12 + len(body) + pad)
		var th [12]byte
		copy(th[0:4], magic)
		binary.LittleEndian.PutUint32(th[4:8], tagSize)
		binary.LittleEndian.PutUint32(th[8:12], uint32(len(body)))
		tags.Write(th[:])
		tags.Write(body)
		for i := 0; i < pad; i++ {
			tags.WriteByte(0)
		}
	}
	writeTag("EPYT", []byte("rdsk"))
	writeTag("ATAD", payload)
	if encrypted {
		writeTag("GABK", []byte{1, 2, 3, 4})
	}
	var hdr [20]byte
	copy(hdr[0:4], "3gmI")
	binary.LittleEndian.PutUint32(hdr[4:8], uint32(20+tags.Len()))
	binary.LittleEndian.PutUint32(hdr[8:12], uint32(tags.Len()))
	return append(hdr[:], tags.Bytes()...)
}

func TestExtractImg3Data(t *testing.T) {
	dir := t.TempDir()
	payload := []byte("hello-ios-10-3-3-ramdisk!")
	sum := sha256.Sum256(payload)
	want := hex.EncodeToString(sum[:])

	valid := filepath.Join(dir, "valid.dmg")
	out := filepath.Join(dir, "out.dmg")
	if err := os.WriteFile(valid, buildTestImg3(payload, false), 0644); err != nil {
		t.Fatal(err)
	}
	got, err := extractImg3Data(valid, out)
	if err != nil {
		t.Fatalf("extractImg3Data failed: %v", err)
	}
	if got != want {
		t.Fatalf("sha256 mismatch: got %s, want %s", got, want)
	}
	raw, err := os.ReadFile(out)
	if err != nil || !bytes.Equal(raw, payload) {
		t.Fatalf("payload mismatch: %q %v", raw, err)
	}

	enc := filepath.Join(dir, "enc.dmg")
	if err := os.WriteFile(enc, buildTestImg3(payload, true), 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := extractImg3Data(enc, filepath.Join(dir, "enc.out")); err == nil {
		t.Fatal("expected error for encrypted Img3")
	}

	bad := filepath.Join(dir, "bad.dmg")
	if err := os.WriteFile(bad, []byte("not-an-img3-container-at-all"), 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := extractImg3Data(bad, filepath.Join(dir, "bad.out")); err == nil {
		t.Fatal("expected error for non-Img3 input")
	}
}

func TestShouldExcludeRamdiskPath(t *testing.T) {
	excluded := []string{
		".Trashes",
		"System/Library/Frameworks/UIKit.framework/UIKit",
		"System/Library/PrivateFrameworks/Foo.framework",
		"usr/bin/ls",
		"usr/lib/libTelephonyUtilDynamic.dylib",
		"mnt1",
	}
	for _, p := range excluded {
		if !shouldExcludeRamdiskPath(p) {
			t.Errorf("expected excluded: %s", p)
		}
	}
	kept := []string{
		"usr/lib/dyld",
		"usr/lib/libSystem.B.dylib",
		"usr/lib/libc++.1.dylib",
		"System/Library/CoreServices/SystemVersion.plist",
	}
	for _, p := range kept {
		if shouldExcludeRamdiskPath(p) {
			t.Errorf("expected kept: %s", p)
		}
	}
}

func TestApplyLiveExec32Manifest(t *testing.T) {
	bundle := filepath.Join(t.TempDir(), "bundle")
	dest := filepath.Join(t.TempDir(), "dest")
	if err := os.MkdirAll(filepath.Join(bundle, "RootFS/usr/lib"), 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(bundle, "LiveExec32"), []byte("bin"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(bundle, "Info.plist"), []byte("<plist/>"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(bundle, "LICENSES.txt"), []byte("Apache-2.0"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(bundle, "manifest.txt"), []byte("0755 LiveExec32\n0644 Info.plist\n"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := applyLiveExec32Manifest(bundle, dest); err != nil {
		t.Fatalf("applyLiveExec32Manifest failed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dest, "LICENSES.txt")); err == nil {
		t.Fatal("LICENSES.txt should not be copied into runtime bundle")
	}
	if _, err := os.Stat(filepath.Join(dest, "manifest.txt")); err == nil {
		t.Fatal("manifest.txt should not be copied into runtime bundle")
	}
	if _, err := os.Stat(filepath.Join(dest, "LiveExec32")); err != nil {
		t.Fatalf("missing LiveExec32: %v", err)
	}
}
