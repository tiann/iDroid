// SPDX-License-Identifier: GPL-3.0-or-later

// LiveExec32 runtime verification, extraction, and ARM32 app preparation.
//
// Like tools/fwprep/sileo.go, iDroid carries no third-party binaries: the user who turns
// "32-bit apps (LiveExec32)" on in Settings downloads the pinned release asset directly
// from LiveContainer/LiveExec32 over HTTPS (verified by size and SHA-256). This file is
// the single source of truth shared by the Android app (libfwprep.so) and host tests:
//
//   fwprep liveexec32 list
//   fwprep liveexec32 unpack [-skip-verify] DOWNLOADS DEST
//   fwprep liveexec32 prepare -runtime RUNTIME_DIR -app APP_DIR
//
// Clean-room implementation referencing only public Mach-O / Fat Mach-O headers and
// LiveExec32's standalone bundle conventions (__TEXT,__lc32shim, __TEXT,__lc32standalone,
// Frameworks/, and RootFS/).
package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/blacktop/go-plist"
)

type liveExec32Input struct {
	name   string
	size   int64
	sha256 string
	url    string
}

var liveExec32Inputs = []liveExec32Input{
	{
		name:   "com.kdt.liveexec32_0.0.1.ipa",
		size:   15134182,
		sha256: "73c416f284e9470faeef1965122718d626fa8b2857cd9c54ad7f7e34b94aff54",
		url:    "https://github.com/LiveContainer/LiveExec32/releases/download/nightly/com.kdt.liveexec32_0.0.1.ipa",
	},
}

const (
	lc32ShimMarker       = "LiveExec32InjectedShim:1"
	lc32StandaloneMarker = "LiveExec32Standalone:1"

	machoMagic32      uint32 = 0xFEEDFACE
	machoMagic64      uint32 = 0xFEEDFACF
	fatMagicBE        uint32 = 0xCAFEBABE
	fatMagic64BE      uint32 = 0xCAFEBABF
	cpuTypeARM        uint32 = 0x0000000C
	cpuTypeARM64      uint32 = 0x0100000C
	cpuSubMask        uint32 = 0x00FFFFFF
	cpuSubArmV6       uint32 = 6
	cpuSubArmV7       uint32 = 9
	cpuSubArmV7S      uint32 = 11
	mhExecute         uint32 = 2
	platformIOS       uint32 = 2
	lcCodeSignature   uint32 = 0x1D
	lcEncryptionInfo  uint32 = 0x21
	lcVersionMinIOS   uint32 = 0x25
	lcBuildVersion    uint32 = 0x32
	lc32MaxFatSlices         = 32
	lc32MaxLoadCmds          = 65536
	lc32FatAlignExp   uint32 = 14 // 16 KiB
	lc32PageSize      uint64 = 16384
	lc32MaxPlistBytes        = 16 << 20
	lc32MaxMachOBytes        = 512 << 20
)

var errLC32Encrypted = errors.New("encrypted ARM32 executable")

type machoSliceInfo struct {
	cpuType    uint32
	cpuSubtype uint32
	fileType   uint32
	offset     uint64
	size       uint64
	align      uint32
	is64       bool
	encrypted  bool
	hasBuild   bool
	platform   uint32
	sdk        uint32
	hasShim    bool
	hasStand   bool
}

func liveExec32Cmd(args []string) error {
	if len(args) < 1 {
		usage()
	}
	switch args[0] {
	case "list":
		if len(args) != 1 {
			usage()
		}
		for _, in := range liveExec32Inputs {
			fmt.Printf("%s\t%d\t%s\t%s\n", in.name, in.size, in.sha256, in.url)
		}
		return nil
	case "ramdisk-info":
		if len(args) != 1 {
			usage()
		}
		fmt.Printf("%s\t%s\t%s\t%s\n",
			lc32RamdiskComponent, lc32RamdiskComponentSHA256,
			lc32RamdiskPayloadSHA256, lc32RamdiskIPSWURL)
		return nil
	case "assemble":
		if len(args) != 4 {
			usage()
		}
		return assembleLiveExec32(args[1], args[2], args[3])
	case "unpack":
		fs := flag.NewFlagSet("liveexec32 unpack", flag.ContinueOnError)
		skipVerify := fs.Bool("skip-verify", false, "skip pinned size and SHA-256 verification (tests only)")
		if err := fs.Parse(args[1:]); err != nil {
			return err
		}
		if fs.NArg() != 2 {
			usage()
		}
		return liveExec32Unpack(fs.Arg(0), fs.Arg(1), liveExec32Inputs, *skipVerify)
	case "prepare":
		fs := flag.NewFlagSet("liveexec32 prepare", flag.ContinueOnError)
		runtimeDir := fs.String("runtime", "", "extracted LiveExec32.app directory")
		appDir := fs.String("app", "", "unpacked .app bundle directory to prepare")
		if err := fs.Parse(args[1:]); err != nil {
			return err
		}
		if *runtimeDir == "" || *appDir == "" || fs.NArg() != 0 {
			usage()
		}
		status, detail, err := liveExec32Prepare(*runtimeDir, *appDir)
		if err != nil {
			if errors.Is(err, errLC32Encrypted) {
				fmt.Printf("error\tencrypted\n")
			}
			return err
		}
		fmt.Printf("%s\t%s\n", status, detail)
		return nil
	default:
		usage()
		return nil
	}
}

func liveExec32Verify(p string, in liveExec32Input) error {
	f, err := os.Open(p)
	if err != nil {
		return err
	}
	defer f.Close()
	h := sha256.New()
	n, err := io.Copy(h, f)
	if err != nil {
		return err
	}
	if n != in.size || hex.EncodeToString(h.Sum(nil)) != in.sha256 {
		return fmt.Errorf("%s is not the expected file from %s (size or SHA-256 differs)", in.name, in.url)
	}
	return nil
}

func liveExec32SafeRelPath(raw string) (string, error) {
	if raw == "" || strings.ContainsRune(raw, 0) || strings.HasPrefix(raw, "/") || strings.ContainsRune(raw, '\\') {
		return "", fmt.Errorf("unsafe archive path: %q", raw)
	}
	parts := strings.Split(strings.TrimSuffix(raw, "/"), "/")
	for _, part := range parts {
		if part == "" || part == "." || part == ".." {
			return "", fmt.Errorf("unsafe archive path: %q", raw)
		}
	}
	return strings.Join(parts, "/"), nil
}

func liveExec32SymlinkSafe(root, linkPath, target string) bool {
	if target == "" || strings.ContainsRune(target, 0) || strings.HasPrefix(target, "/") {
		return false
	}
	cleanRoot := filepath.Clean(root)
	cleanLink := filepath.Clean(linkPath)
	relLink, err := filepath.Rel(cleanRoot, cleanLink)
	if err != nil || relLink == "." || relLink == ".." || strings.HasPrefix(relLink, ".."+string(filepath.Separator)) {
		return false
	}
	resolved := filepath.Clean(filepath.Join(filepath.Dir(cleanLink), filepath.FromSlash(target)))
	relTarget, err := filepath.Rel(cleanRoot, resolved)
	if err != nil || relTarget == ".." || strings.HasPrefix(relTarget, ".."+string(filepath.Separator)) {
		return false
	}
	return true
}

func liveExec32Unpack(downloadsDir, destDir string, inputs []liveExec32Input, skipVerify bool) error {
	if len(inputs) == 0 {
		return errors.New("no LiveExec32 inputs configured")
	}
	ipaPath := filepath.Join(downloadsDir, inputs[0].name)
	if !skipVerify {
		if err := liveExec32Verify(ipaPath, inputs[0]); err != nil {
			return err
		}
	}
	zr, err := zip.OpenReader(ipaPath)
	if err != nil {
		return fmt.Errorf("open %s: %w", inputs[0].name, err)
	}
	defer zr.Close()

	absDest, err := filepath.Abs(destDir)
	if err != nil {
		return err
	}
	parent := filepath.Dir(absDest)
	if err := os.MkdirAll(parent, 0755); err != nil {
		return err
	}
	stage := filepath.Join(parent, fmt.Sprintf(".%s.part.%d", filepath.Base(absDest), os.Getpid()))
	if err := os.RemoveAll(stage); err != nil {
		return err
	}
	if err := os.MkdirAll(stage, 0755); err != nil {
		return err
	}
	defer os.RemoveAll(stage)

	const prefix = "Payload/LiveExec32.app/"
	type pendingLink struct {
		rel    string
		target string
		mode   fs.FileMode
	}
	var links []pendingLink
	foundAny := false

	for _, f := range zr.File {
		name := f.Name
		if !strings.HasPrefix(name, prefix) {
			continue
		}
		foundAny = true
		sub := strings.TrimPrefix(name, prefix)
		if sub == "" || sub == "/" {
			continue
		}
		isDir := strings.HasSuffix(sub, "/") || f.FileInfo().IsDir()
		rel, err := liveExec32SafeRelPath(sub)
		if err != nil {
			return err
		}
		dst := filepath.Join(stage, filepath.FromSlash(rel))
		mode := f.Mode()
		switch {
		case mode&fs.ModeSymlink != 0:
			rc, err := f.Open()
			if err != nil {
				return err
			}
			targetBytes, err := io.ReadAll(io.LimitReader(rc, 4096))
			rc.Close()
			if err != nil {
				return err
			}
			target := string(targetBytes)
			if !liveExec32SymlinkSafe(stage, dst, target) {
				return fmt.Errorf("unsafe symlink in archive: %s -> %s", rel, target)
			}
			links = append(links, pendingLink{rel: rel, target: target, mode: mode})
		case isDir:
			perm := mode.Perm()
			if perm == 0 {
				perm = 0755
			}
			if err := os.MkdirAll(dst, perm|0700); err != nil {
				return err
			}
		case mode.IsRegular() || mode&fs.ModeType == 0:
			if err := os.MkdirAll(filepath.Dir(dst), 0755); err != nil {
				return err
			}
			rc, err := f.Open()
			if err != nil {
				return err
			}
			perm := mode.Perm()
			if perm == 0 {
				perm = 0644
			}
			out, err := os.OpenFile(dst, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, perm)
			if err != nil {
				rc.Close()
				return err
			}
			_, copyErr := io.Copy(out, rc)
			closeErr := out.Close()
			rc.Close()
			if copyErr != nil {
				return copyErr
			}
			if closeErr != nil {
				return closeErr
			}
			if err := os.Chmod(dst, perm); err != nil {
				return err
			}
		default:
			return fmt.Errorf("unsupported archive entry type for %s", rel)
		}
	}
	if !foundAny {
		return errors.New("IPA does not contain Payload/LiveExec32.app/")
	}
	for _, l := range links {
		dst := filepath.Join(stage, filepath.FromSlash(l.rel))
		if err := os.MkdirAll(filepath.Dir(dst), 0755); err != nil {
			return err
		}
		_ = os.Remove(dst)
		if err := os.Symlink(l.target, dst); err != nil {
			return err
		}
	}
	if _, _, err := validateLiveExec32Runtime(stage); err != nil {
		return fmt.Errorf("invalid LiveExec32 runtime: %w", err)
	}

	backup := filepath.Join(parent, fmt.Sprintf(".%s.old.%d", filepath.Base(absDest), os.Getpid()))
	_ = os.RemoveAll(backup)
	hadOld := false
	if _, err := os.Lstat(absDest); err == nil {
		if err := os.Rename(absDest, backup); err != nil {
			return err
		}
		hadOld = true
	}
	if err := os.Rename(stage, absDest); err != nil {
		if hadOld {
			_ = os.Rename(backup, absDest)
		}
		return err
	}
	if hadOld {
		_ = os.RemoveAll(backup)
	}
	return nil
}

func readPlistDict(p string) (map[string]any, error) {
	info, err := os.Lstat(p)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Size() == 0 || info.Size() > lc32MaxPlistBytes {
		return nil, fmt.Errorf("invalid Info.plist: %s", p)
	}
	raw, err := os.ReadFile(p)
	if err != nil {
		return nil, err
	}
	var dict map[string]any
	if _, err := plist.Unmarshal(raw, &dict); err != nil {
		return nil, err
	}
	if dict == nil {
		return nil, fmt.Errorf("Info.plist is not a dictionary: %s", p)
	}
	return dict, nil
}

func safeExecutableName(v any) (string, bool) {
	s, ok := v.(string)
	if !ok || s == "" || s == "." || s == ".." || strings.ContainsRune(s, '/') || strings.ContainsRune(s, 0) {
		return "", false
	}
	return s, true
}

func isValidVersion(s string) bool {
	if s == "" {
		return false
	}
	parts := strings.Split(s, ".")
	if len(parts) > 3 {
		return false
	}
	for _, p := range parts {
		if p == "" {
			return false
		}
		for i := 0; i < len(p); i++ {
			if p[i] < '0' || p[i] > '9' {
				return false
			}
		}
	}
	return true
}

func compareVersions(a, b string) int {
	pa := strings.Split(a, ".")
	pb := strings.Split(b, ".")
	for i := 0; i < 3; i++ {
		var va, vb int
		if i < len(pa) {
			va, _ = strconv.Atoi(pa[i])
		}
		if i < len(pb) {
			vb, _ = strconv.Atoi(pb[i])
		}
		if va < vb {
			return -1
		}
		if va > vb {
			return 1
		}
	}
	return 0
}

func readMachOFile(p string) ([]byte, []machoSliceInfo, error) {
	st, err := os.Lstat(p)
	if err != nil {
		return nil, nil, err
	}
	if !st.Mode().IsRegular() || st.Size() < 28 || st.Size() > lc32MaxMachOBytes {
		return nil, nil, fmt.Errorf("invalid Mach-O file: %s", p)
	}
	data, err := os.ReadFile(p)
	if err != nil {
		return nil, nil, err
	}
	slices, err := parseMachO(data)
	if err != nil {
		return nil, nil, err
	}
	return data, slices, nil
}

func rangeFits(off, size, total uint64) bool {
	return off <= total && size <= total-off
}

func parseMachO(data []byte) ([]machoSliceInfo, error) {
	total := uint64(len(data))
	if total < 28 {
		return nil, errors.New("Mach-O file too short")
	}
	beMagic := binary.BigEndian.Uint32(data[0:4])
	if beMagic == fatMagicBE || beMagic == fatMagic64BE {
		wide := beMagic == fatMagic64BE
		n := binary.BigEndian.Uint32(data[4:8])
		if n == 0 || n > lc32MaxFatSlices {
			return nil, fmt.Errorf("invalid fat slice count: %d", n)
		}
		entSize := uint64(20)
		if wide {
			entSize = 32
		}
		hdrEnd := uint64(8) + uint64(n)*entSize
		if !rangeFits(0, hdrEnd, total) {
			return nil, errors.New("truncated fat header")
		}
		slices := make([]machoSliceInfo, 0, n)
		for i := uint32(0); i < n; i++ {
			ent := data[8+uint64(i)*entSize : 8+uint64(i+1)*entSize]
			var off, size uint64
			var align uint32
			if wide {
				off = binary.BigEndian.Uint64(ent[8:16])
				size = binary.BigEndian.Uint64(ent[16:24])
				align = binary.BigEndian.Uint32(ent[24:28])
			} else {
				off = uint64(binary.BigEndian.Uint32(ent[8:12]))
				size = uint64(binary.BigEndian.Uint32(ent[12:16]))
				align = binary.BigEndian.Uint32(ent[16:20])
			}
			if align > 20 || off < hdrEnd || !rangeFits(off, size, total) {
				return nil, fmt.Errorf("invalid fat slice %d bounds", i)
			}
			info, err := parseMachOSlice(data[off:off+size], off, size, align)
			if err != nil {
				return nil, err
			}
			slices = append(slices, info)
		}
		return slices, nil
	}
	info, err := parseMachOSlice(data, 0, total, lc32FatAlignExp)
	if err != nil {
		return nil, err
	}
	return []machoSliceInfo{info}, nil
}

func fixedCString(b []byte) string {
	if i := bytes.IndexByte(b, 0); i >= 0 {
		b = b[:i]
	}
	return string(b)
}

func parseMachOSlice(slice []byte, fileOff, size uint64, align uint32) (machoSliceInfo, error) {
	if len(slice) < 28 {
		return machoSliceInfo{}, errors.New("truncated Mach-O slice header")
	}
	magic := binary.LittleEndian.Uint32(slice[0:4])
	var info machoSliceInfo
	var hdrSize uint64
	switch magic {
	case machoMagic32:
		info.is64 = false
		hdrSize = 28
	case machoMagic64:
		if len(slice) < 32 {
			return machoSliceInfo{}, errors.New("truncated Mach-O 64 header")
		}
		info.is64 = true
		hdrSize = 32
	default:
		return machoSliceInfo{}, fmt.Errorf("unsupported Mach-O magic %#x", magic)
	}
	info.cpuType = binary.LittleEndian.Uint32(slice[4:8])
	info.cpuSubtype = binary.LittleEndian.Uint32(slice[8:12])
	info.fileType = binary.LittleEndian.Uint32(slice[12:16])
	info.offset = fileOff
	info.size = size
	info.align = align
	ncmds := binary.LittleEndian.Uint32(slice[16:20])
	sizeofcmds := uint64(binary.LittleEndian.Uint32(slice[20:24]))
	if ncmds > lc32MaxLoadCmds || !rangeFits(hdrSize, sizeofcmds, uint64(len(slice))) {
		return machoSliceInfo{}, errors.New("invalid Mach-O load command table")
	}
	off := hdrSize
	end := hdrSize + sizeofcmds
	for i := uint32(0); i < ncmds; i++ {
		if !rangeFits(off, 8, end) {
			return machoSliceInfo{}, errors.New("truncated Mach-O load command")
		}
		cmd := binary.LittleEndian.Uint32(slice[off : off+4])
		cmdSize := uint64(binary.LittleEndian.Uint32(slice[off+4 : off+8]))
		if cmdSize < 8 || !rangeFits(off, cmdSize, end) {
			return machoSliceInfo{}, errors.New("invalid Mach-O load command size")
		}
		body := slice[off : off+cmdSize]
		switch cmd {
		case lcEncryptionInfo:
			if !info.is64 && cmdSize >= 20 {
				cryptID := binary.LittleEndian.Uint32(body[16:20])
				if cryptID != 0 {
					info.encrypted = true
				}
			}
		case lcVersionMinIOS:
			if cmdSize >= 16 && !info.hasBuild {
				info.platform = platformIOS
				info.sdk = binary.LittleEndian.Uint32(body[12:16])
			}
		case lcBuildVersion:
			if cmdSize >= 24 {
				info.hasBuild = true
				info.platform = binary.LittleEndian.Uint32(body[8:12])
				info.sdk = binary.LittleEndian.Uint32(body[16:20])
			}
		case lcSegment64:
			if info.is64 && cmdSize >= 72 {
				segName := fixedCString(body[8:24])
				nsects := uint64(binary.LittleEndian.Uint32(body[64:68]))
				if segName == "__TEXT" && rangeFits(72, nsects*80, cmdSize) {
					for s := uint64(0); s < nsects; s++ {
						sect := body[72+s*80 : 72+(s+1)*80]
						sectName := fixedCString(sect[0:16])
						sectSeg := fixedCString(sect[16:32])
						if sectSeg != "__TEXT" {
							continue
						}
						if sectName == "__lc32shim" || sectName == "__lc32standalone" {
							sSize := binary.LittleEndian.Uint64(sect[40:48])
							sOff := uint64(binary.LittleEndian.Uint32(sect[48:52]))
							if rangeFits(sOff, sSize, uint64(len(slice))) {
								content := slice[sOff : sOff+sSize]
								if sectName == "__lc32shim" && bytes.Contains(content, []byte(lc32ShimMarker)) {
									info.hasShim = true
								}
								if sectName == "__lc32standalone" && bytes.Contains(content, []byte(lc32StandaloneMarker)) {
									info.hasStand = true
								}
							}
						}
					}
				}
			}
		}
		off += cmdSize
	}
	return info, nil
}

func validateLiveExec32Runtime(runtimeDir string) (string, machoSliceInfo, error) {
	info, err := readPlistDict(filepath.Join(runtimeDir, "Info.plist"))
	if err != nil {
		return "", machoSliceInfo{}, err
	}
	exeName, ok := safeExecutableName(info["CFBundleExecutable"])
	if !ok {
		return "", machoSliceInfo{}, errors.New("runtime Info.plist missing valid CFBundleExecutable")
	}
	minOS, ok := info["MinimumOSVersion"].(string)
	if !ok || !isValidVersion(minOS) {
		return "", machoSliceInfo{}, errors.New("runtime Info.plist missing valid MinimumOSVersion")
	}
	mustRegular := []string{
		filepath.Join(runtimeDir, exeName),
		filepath.Join(runtimeDir, "Frameworks", "LiveExec32Shared.framework", "LiveExec32Shared"),
		filepath.Join(runtimeDir, "RootFS", "usr", "lib", "dyld"),
		filepath.Join(runtimeDir, "RootFS", "System", "Library", "Frameworks", "LC32.framework", "LC32"),
	}
	for _, p := range mustRegular {
		st, err := os.Lstat(p)
		if err != nil || !st.Mode().IsRegular() {
			return "", machoSliceInfo{}, fmt.Errorf("missing required runtime file: %s", p)
		}
	}
	mustNonEmptyLib := []string{
		filepath.Join(runtimeDir, "RootFS", "usr", "lib", "libSystem.B.dylib"),
		filepath.Join(runtimeDir, "RootFS", "usr", "lib", "libstdc++.6.dylib"),
	}
	for _, p := range mustNonEmptyLib {
		st, err := os.Lstat(p)
		if err != nil {
			return "", machoSliceInfo{}, fmt.Errorf("missing required runtime library: %s", p)
		}
		if st.Mode()&os.ModeSymlink != 0 {
			target, err := os.Readlink(p)
			if err != nil || !liveExec32SymlinkSafe(runtimeDir, p, target) {
				return "", machoSliceInfo{}, fmt.Errorf("unsafe runtime library symlink: %s", p)
			}
			st, err = os.Stat(p)
			if err != nil {
				return "", machoSliceInfo{}, fmt.Errorf("broken runtime library symlink: %s", p)
			}
		}
		if !st.Mode().IsRegular() || st.Size() == 0 {
			return "", machoSliceInfo{}, fmt.Errorf("invalid or empty required runtime library: %s", p)
		}
	}
	_, slices, err := readMachOFile(filepath.Join(runtimeDir, exeName))
	if err != nil {
		return "", machoSliceInfo{}, err
	}
	for _, sl := range slices {
		if sl.cpuType == cpuTypeARM64 && sl.fileType == mhExecute && sl.hasBuild && sl.platform == platformIOS {
			if !sl.hasShim || !sl.hasStand {
				return "", machoSliceInfo{}, errors.New("runtime launcher lacks standalone markers")
			}
			return minOS, sl, nil
		}
	}
	return "", machoSliceInfo{}, errors.New("runtime executable lacks arm64 iOS launcher slice")
}

func arm32SubtypeRank(sub uint32) int {
	switch sub & cpuSubMask {
	case cpuSubArmV7S:
		return 4
	case cpuSubArmV7:
		return 3
	case cpuSubArmV6:
		return 2
	case 0:
		return 1
	default:
		return 0
	}
}

// patchLauncherSlice updates LC_BUILD_VERSION.sdk to match the guest ARM32 slice (preserving
// minos) and removes any trailing LC_CODE_SIGNATURE command and blob so guest/installer's
// adhoc_sign.h re-signs slice 0 cleanly with fresh SHA-256 page hashes and entitlements.
func patchLauncherSlice(orig []byte, guestSDK uint32) ([]byte, error) {
	slice := make([]byte, len(orig))
	copy(slice, orig)
	if len(slice) < 32 || binary.LittleEndian.Uint32(slice[0:4]) != machoMagic64 {
		return nil, errors.New("launcher slice is not 64-bit Mach-O")
	}
	ncmds := binary.LittleEndian.Uint32(slice[16:20])
	sizeofcmds := uint64(binary.LittleEndian.Uint32(slice[20:24]))
	hdrSize := uint64(32)
	if ncmds > lc32MaxLoadCmds || !rangeFits(hdrSize, sizeofcmds, uint64(len(slice))) {
		return nil, errors.New("launcher slice has invalid load command table")
	}

	off := hdrSize
	end := hdrSize + sizeofcmds
	csCmdOff := uint64(0)
	csCmdSize := uint64(0)
	csDataOff := uint64(0)
	csDataSize := uint64(0)
	linkeditOff := uint64(0)

	for i := uint32(0); i < ncmds; i++ {
		if !rangeFits(off, 8, end) {
			return nil, errors.New("truncated launcher load command")
		}
		cmd := binary.LittleEndian.Uint32(slice[off : off+4])
		cmdSize := uint64(binary.LittleEndian.Uint32(slice[off+4 : off+8]))
		if cmdSize < 8 || !rangeFits(off, cmdSize, end) {
			return nil, errors.New("invalid launcher load command size")
		}
		if cmd == lcBuildVersion && cmdSize >= 24 && guestSDK != 0 {
			binary.LittleEndian.PutUint32(slice[off+16:off+20], guestSDK)
		} else if cmd == lcSegment64 && cmdSize >= 72 {
			if fixedCString(slice[off+8:off+24]) == "__LINKEDIT" {
				linkeditOff = off
			}
		} else if cmd == lcCodeSignature && cmdSize >= 16 {
			csCmdOff = off
			csCmdSize = cmdSize
			csDataOff = uint64(binary.LittleEndian.Uint32(slice[off+8 : off+12]))
			csDataSize = uint64(binary.LittleEndian.Uint32(slice[off+12 : off+16]))
		}
		off += cmdSize
	}

	// Strip trailing LC_CODE_SIGNATURE so adhoc_sign.h signs from a clean slate with fresh hashes.
	if csCmdSize > 0 && csDataOff <= uint64(len(slice)) && csDataSize <= uint64(len(slice))-csDataOff {
		onlyZerosAfter := true
		for i := csDataOff + csDataSize; i < uint64(len(slice)); i++ {
			if slice[i] != 0 {
				onlyZerosAfter = false
				break
			}
		}
		if onlyZerosAfter {
			// Shift remaining load commands left over the removed LC_CODE_SIGNATURE.
			copy(slice[csCmdOff:end-csCmdSize], slice[csCmdOff+csCmdSize:end])
			for i := end - csCmdSize; i < end; i++ {
				slice[i] = 0
			}
			binary.LittleEndian.PutUint32(slice[16:20], ncmds-1)
			binary.LittleEndian.PutUint32(slice[20:24], uint32(sizeofcmds-csCmdSize))
			// Truncate signature payload and update __LINKEDIT filesize/vmsize if present.
			slice = slice[:csDataOff]
			if linkeditOff > 0 {
				adjOff := linkeditOff
				if adjOff > csCmdOff {
					adjOff -= csCmdSize
				}
				leFileOff := binary.LittleEndian.Uint64(slice[adjOff+40 : adjOff+48])
				if csDataOff >= leFileOff {
					newFileSize := csDataOff - leFileOff
					newVMSize := (newFileSize + lc32PageSize - 1) & ^(lc32PageSize - 1)
					binary.LittleEndian.PutUint64(slice[adjOff+48:adjOff+56], newFileSize)
					binary.LittleEndian.PutUint64(slice[adjOff+32:adjOff+40], newVMSize)
				}
			}
		}
	}
	return slice, nil
}

func alignUp(v, align uint64) uint64 {
	return (v + align - 1) & ^(align - 1)
}

func buildFatBinary(arm64Slice []byte, arm64Subtype uint32, arm32Raw []byte, arm32Slices []machoSliceInfo) []byte {
	type outSlice struct {
		cpuType    uint32
		cpuSubtype uint32
		align      uint32
		data       []byte
		offset     uint64
	}
	list := make([]outSlice, 0, 1+len(arm32Slices))
	list = append(list, outSlice{
		cpuType:    cpuTypeARM64,
		cpuSubtype: arm64Subtype,
		align:      lc32FatAlignExp,
		data:       arm64Slice,
	})
	for _, s := range arm32Slices {
		al := s.align
		if al < lc32FatAlignExp {
			al = lc32FatAlignExp
		}
		list = append(list, outSlice{
			cpuType:    s.cpuType,
			cpuSubtype: s.cpuSubtype,
			align:      al,
			data:       arm32Raw[s.offset : s.offset+s.size],
		})
	}
	hdrSize := uint64(8) + uint64(len(list))*20
	cursor := hdrSize
	for i := range list {
		cursor = alignUp(cursor, 1<<list[i].align)
		list[i].offset = cursor
		cursor += uint64(len(list[i].data))
	}
	out := make([]byte, cursor)
	binary.BigEndian.PutUint32(out[0:4], fatMagicBE)
	binary.BigEndian.PutUint32(out[4:8], uint32(len(list)))
	for i, s := range list {
		ent := out[8+i*20 : 8+(i+1)*20]
		binary.BigEndian.PutUint32(ent[0:4], s.cpuType)
		binary.BigEndian.PutUint32(ent[4:8], s.cpuSubtype)
		binary.BigEndian.PutUint32(ent[8:12], uint32(s.offset))
		binary.BigEndian.PutUint32(ent[12:16], uint32(len(s.data)))
		binary.BigEndian.PutUint32(ent[16:20], s.align)
		copy(out[s.offset:s.offset+uint64(len(s.data))], s.data)
	}
	return out
}

func copyTreePreserveLinks(src, dst string) error {
	info, err := os.Lstat(src)
	if err != nil {
		return err
	}
	switch {
	case info.Mode()&os.ModeSymlink != 0:
		target, err := os.Readlink(src)
		if err != nil {
			return err
		}
		if err := os.MkdirAll(filepath.Dir(dst), 0755); err != nil {
			return err
		}
		return os.Symlink(target, dst)
	case info.IsDir():
		perm := info.Mode().Perm()
		if perm == 0 {
			perm = 0755
		}
		if err := os.MkdirAll(dst, perm|0700); err != nil {
			return err
		}
		entries, err := os.ReadDir(src)
		if err != nil {
			return err
		}
		for _, e := range entries {
			if err := copyTreePreserveLinks(filepath.Join(src, e.Name()), filepath.Join(dst, e.Name())); err != nil {
				return err
			}
		}
		return os.Chmod(dst, perm)
	case info.Mode().IsRegular():
		if err := os.MkdirAll(filepath.Dir(dst), 0755); err != nil {
			return err
		}
		in, err := os.Open(src)
		if err != nil {
			return err
		}
		defer in.Close()
		perm := info.Mode().Perm()
		out, err := os.OpenFile(dst, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, perm)
		if err != nil {
			return err
		}
		_, copyErr := io.Copy(out, in)
		closeErr := out.Close()
		if copyErr != nil {
			return copyErr
		}
		if closeErr != nil {
			return closeErr
		}
		return os.Chmod(dst, perm)
	default:
		return fmt.Errorf("unsupported file type: %s", src)
	}
}

func updateAppInfoPlist(info map[string]any, runtimeMinOS string) error {
	if orig, ok := info["MinimumOSVersion"].(string); !ok || !isValidVersion(orig) || compareVersions(orig, runtimeMinOS) < 0 {
		info["MinimumOSVersion"] = runtimeMinOS
	}
	delete(info, "UISupportedDevices")
	if lsMin, ok := info["LSMinimumSystemVersion"].(string); ok {
		if !isValidVersion(lsMin) || compareVersions(lsMin, runtimeMinOS) < 0 {
			info["LSMinimumSystemVersion"] = runtimeMinOS
		}
	}
	archKeys := map[string]bool{
		"armv6": true, "armv7": true, "armv7s": true, "arm64": true, "arm64e": true,
	}
	switch caps := info["UIRequiredDeviceCapabilities"].(type) {
	case nil:
		info["UIRequiredDeviceCapabilities"] = []string{"arm64"}
	case []any:
		out := make([]any, 0, len(caps)+1)
		for _, item := range caps {
			if s, ok := item.(string); ok && archKeys[s] {
				continue
			}
			out = append(out, item)
		}
		out = append(out, "arm64")
		info["UIRequiredDeviceCapabilities"] = out
	case []string:
		out := make([]string, 0, len(caps)+1)
		for _, s := range caps {
			if archKeys[s] {
				continue
			}
			out = append(out, s)
		}
		out = append(out, "arm64")
		info["UIRequiredDeviceCapabilities"] = out
	case map[string]any:
		for k := range archKeys {
			delete(caps, k)
		}
		caps["arm64"] = true
		info["UIRequiredDeviceCapabilities"] = caps
	default:
		return errors.New("UIRequiredDeviceCapabilities must be an array or dictionary")
	}
	info["CFBundleSupportedPlatforms"] = []string{"iPhoneOS"}
	return nil
}

func liveExec32Prepare(runtimeDir, appDir string) (status, detail string, err error) {
	infoPath := filepath.Join(appDir, "Info.plist")
	info, err := readPlistDict(infoPath)
	if err != nil {
		return "", "", err
	}
	bundleID, ok := info["CFBundleIdentifier"].(string)
	if !ok || bundleID == "" {
		return "", "", errors.New("app Info.plist missing CFBundleIdentifier")
	}
	exeName, ok := safeExecutableName(info["CFBundleExecutable"])
	if !ok {
		return "", "", errors.New("app Info.plist missing valid CFBundleExecutable")
	}
	if strings.HasPrefix(exeName, "LiveExec32") {
		return "", "", errors.New("game executable uses the reserved LiveExec32 prefix")
	}
	exePath := filepath.Join(appDir, exeName)
	rawExe, slices, err := readMachOFile(exePath)
	if err != nil {
		// Leave non-Mach-O or unreadable executables for idroid-installd's standard error path.
		return "skipped", "non-arm32", nil
	}
	hasArm64 := false
	allArm32Exec := len(slices) > 0
	for _, sl := range slices {
		if sl.cpuType == cpuTypeARM64 {
			hasArm64 = true
		}
		if sl.cpuType != cpuTypeARM || sl.fileType != mhExecute {
			allArm32Exec = false
		}
	}
	if hasArm64 {
		return "skipped", "native", nil
	}
	if !allArm32Exec {
		return "skipped", "non-arm32", nil
	}
	bestRank := -1
	var guestSDK uint32
	for _, sl := range slices {
		if sl.encrypted {
			return "", "", errLC32Encrypted
		}
		r := arm32SubtypeRank(sl.cpuSubtype)
		if r > bestRank && sl.sdk != 0 {
			bestRank = r
			guestSDK = sl.sdk
		}
	}

	// Pre-flight collision checks before mutating anything in appDir.
	if _, err := os.Lstat(filepath.Join(appDir, "RootFS")); err == nil {
		return "", "", errors.New("app bundle already contains RootFS")
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", "", err
	}
	appFw := filepath.Join(appDir, "Frameworks")
	if st, err := os.Lstat(appFw); err == nil {
		if st.Mode()&os.ModeSymlink != 0 || !st.IsDir() {
			return "", "", errors.New("app Frameworks is not a real directory")
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", "", err
	}

	rtMinOS, launcherInfo, err := validateLiveExec32Runtime(runtimeDir)
	if err != nil {
		return "", "", err
	}
	rtInfo, err := readPlistDict(filepath.Join(runtimeDir, "Info.plist"))
	if err != nil {
		return "", "", err
	}
	rtExeName, _ := safeExecutableName(rtInfo["CFBundleExecutable"])
	rtRaw, _, err := readMachOFile(filepath.Join(runtimeDir, rtExeName))
	if err != nil {
		return "", "", err
	}
	rtFw := filepath.Join(runtimeDir, "Frameworks")
	rtFwEntries, err := os.ReadDir(rtFw)
	if err != nil {
		return "", "", err
	}
	for _, e := range rtFwEntries {
		if e.Name() == "LC32HelpUI.framework" {
			continue
		}
		if _, err := os.Lstat(filepath.Join(appFw, e.Name())); err == nil {
			return "", "", fmt.Errorf("framework collision: %s", e.Name())
		}
	}

	// Patch launcher slice and assemble universal FAT binary.
	patchedLauncher, err := patchLauncherSlice(rtRaw[launcherInfo.offset:launcherInfo.offset+launcherInfo.size], guestSDK)
	if err != nil {
		return "", "", err
	}
	fat := buildFatBinary(patchedLauncher, launcherInfo.cpuSubtype, rawExe, slices)

	// Update Info.plist bytes before committing writes.
	if err := updateAppInfoPlist(info, rtMinOS); err != nil {
		return "", "", err
	}
	plistOut, err := plist.Marshal(info, plist.BinaryFormat)
	if err != nil {
		return "", "", err
	}

	tmpExe := filepath.Join(appDir, exeName+".lc32.tmp")
	if err := os.WriteFile(tmpExe, fat, 0755); err != nil {
		return "", "", err
	}
	if err := os.Rename(tmpExe, exePath); err != nil {
		_ = os.Remove(tmpExe)
		return "", "", err
	}
	if err := os.MkdirAll(appFw, 0755); err != nil {
		return "", "", err
	}
	for _, e := range rtFwEntries {
		if e.Name() == "LC32HelpUI.framework" {
			continue
		}
		if err := copyTreePreserveLinks(filepath.Join(rtFw, e.Name()), filepath.Join(appFw, e.Name())); err != nil {
			return "", "", err
		}
	}
	if err := copyTreePreserveLinks(filepath.Join(runtimeDir, "RootFS"), filepath.Join(appDir, "RootFS")); err != nil {
		return "", "", err
	}
	tmpPlist := filepath.Join(appDir, "Info.plist.lc32.tmp")
	if err := os.WriteFile(tmpPlist, plistOut, 0644); err != nil {
		return "", "", err
	}
	if err := os.Rename(tmpPlist, infoPath); err != nil {
		_ = os.Remove(tmpPlist)
		return "", "", err
	}
	_ = os.RemoveAll(filepath.Join(appDir, "_CodeSignature"))
	return "prepared", bundleID, nil
}
