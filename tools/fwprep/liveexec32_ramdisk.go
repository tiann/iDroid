// SPDX-License-Identifier: GPL-3.0-or-later

// Clean-room IMG3 unwrapper and on-device LiveExec32 assembly from:
//   1. The open-source LiveExec32 payload bundled in idroid.apk (assets/liveexec32/)
//   2. Apple's unmodified iOS 10.3.3 32-bit restore ramdisk (058-75249-062.dmg),
//      fetched on-device directly from secure-appldnld.apple.com.
//
// No Apple binaries are ever stored in this repository or in idroid.apk.
package main

import (
	"bufio"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
)

const (
	lc32RamdiskIPSWURL         = "https://secure-appldnld.apple.com/ios10.3.3/091-23384-20170719-CA966D80-6977-11E7-9F96-3E9100BA0AE3/iPhone_4.0_32bit_10.3.3_14G60_Restore.ipsw"
	lc32RamdiskComponent       = "058-75249-062.dmg"
	lc32RamdiskComponentSHA256 = "d50dff8eae1a17cc91369929fdea4dc0cdf815c6b8e11f5809cc16629f3f1a44"
	lc32RamdiskPayloadSHA256   = "3564d16366b053503107288be6cb335b2283cf14838ab64a88017c17a2a6a1bc"
)

func verifyFileSHA256(p, wantHex string) error {
	f, err := os.Open(p)
	if err != nil {
		return err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return err
	}
	got := hex.EncodeToString(h.Sum(nil))
	if !strings.EqualFold(got, wantHex) {
		return fmt.Errorf("%s SHA-256 mismatch: got %s, want %s", filepath.Base(p), got, wantHex)
	}
	return nil
}

// extractImg3Data extracts the unencrypted ATAD payload from an Apple Img3 container
// (magic "3gmI"). Encrypted containers carrying a GABK tag are refused.
func extractImg3Data(inputPath, outputPath string) (string, error) {
	inAbs, err := filepath.Abs(inputPath)
	if err != nil {
		return "", err
	}
	outAbs, err := filepath.Abs(outputPath)
	if err != nil {
		return "", err
	}
	if inAbs == outAbs {
		return "", errors.New("extract-img3: input and output paths must differ")
	}

	src, err := os.Open(inAbs)
	if err != nil {
		return "", err
	}
	defer src.Close()

	st, err := src.Stat()
	if err != nil {
		return "", err
	}
	fileSize := st.Size()
	if fileSize < 20 {
		return "", errors.New("extract-img3: input is shorter than Img3 header")
	}

	var hdr [20]byte
	if _, err := io.ReadFull(src, hdr[:]); err != nil {
		return "", err
	}
	if string(hdr[0:4]) != "3gmI" {
		return "", errors.New("extract-img3: input is not an Img3 container")
	}
	containerSize := int64(binary.LittleEndian.Uint32(hdr[4:8]))
	dataSize := int64(binary.LittleEndian.Uint32(hdr[8:12]))
	if containerSize != fileSize {
		return "", errors.New("extract-img3: invalid Img3 container size")
	}
	if dataSize != containerSize-20 {
		return "", errors.New("extract-img3: invalid Img3 data size")
	}

	var (
		hasData    bool
		dataOffset int64
		dataLen    int64
		encrypted  bool
	)
	for off := int64(20); off < containerSize; {
		if containerSize-off < 12 {
			return "", errors.New("extract-img3: truncated tag header")
		}
		var th [12]byte
		if _, err := src.ReadAt(th[:], off); err != nil {
			return "", err
		}
		magic := string(th[0:4])
		tagSize := int64(binary.LittleEndian.Uint32(th[4:8]))
		payloadSize := int64(binary.LittleEndian.Uint32(th[8:12]))
		if tagSize < 12 || payloadSize > tagSize-12 || tagSize%4 != 0 || off+tagSize > containerSize {
			return "", errors.New("extract-img3: invalid tag size")
		}
		switch magic {
		case "GABK":
			encrypted = true
		case "ATAD":
			if hasData {
				return "", errors.New("extract-img3: multiple DATA tags are unsupported")
			}
			hasData = true
			dataOffset = off + 12
			dataLen = payloadSize
		}
		off += tagSize
	}
	if encrypted {
		return "", errors.New("extract-img3: encrypted Img3 DATA requires decryption")
	}
	if !hasData {
		return "", errors.New("extract-img3: container has no DATA tag")
	}

	if err := os.MkdirAll(filepath.Dir(outAbs), 0o755); err != nil {
		return "", err
	}
	tmp, err := os.CreateTemp(filepath.Dir(outAbs), ".img3-data.*")
	if err != nil {
		return "", err
	}
	tmpPath := tmp.Name()
	defer os.Remove(tmpPath)

	h := sha256.New()
	sr := io.NewSectionReader(src, dataOffset, dataLen)
	if _, err := io.Copy(io.MultiWriter(tmp, h), sr); err != nil {
		tmp.Close()
		return "", err
	}
	if err := tmp.Chmod(0o644); err != nil {
		tmp.Close()
		return "", err
	}
	if err := tmp.Close(); err != nil {
		return "", err
	}
	if err := os.Rename(tmpPath, outAbs); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// shouldExcludeRamdiskPath mirrors GuestMakefile/pack-ramdisk.sh's rsync exclude list.
func shouldExcludeRamdiskPath(rel string) bool {
	rel = strings.TrimPrefix(path.Clean("/"+rel), "/")
	if rel == "" || rel == "." {
		return false
	}
	base := path.Base(rel)
	if base == ".Trashes" || strings.HasPrefix(base, ".HFS+ Private Directory Data") {
		return true
	}
	exact := []string{
		"System/Library/AppleUSBDevice",
		"System/Library/CoreServices/DumpPanic",
		"System/Library/CoreServices/ReportCrash",
		"System/Library/Lockdown",
		"usr/lib/updaters",
		"usr/lib/IOABPLib.dylib",
		"usr/lib/libamsupport.dylib",
		"usr/lib/libauthinstall.dylib",
		"usr/lib/libARI.dylib",
		"usr/lib/libATCommandStudioDynamic.dylib",
		"usr/lib/libBasebandUSB.dylib",
		"usr/lib/libBBUpdaterDynamic.dylib",
		"usr/lib/libCRFSuite.dylib",
		"usr/lib/libFDR.dylib",
		"usr/lib/libH5Dynamic.dylib",
		"usr/lib/libIOAccessoryManager.dylib",
		"usr/lib/libKTLDynamic.dylib",
		"usr/lib/libmav_ipc_router_dynamic.dylib",
		"usr/lib/libPCITransport.dylib",
		"usr/lib/libQMIParserDynamic.dylib",
		"usr/lib/libReverseProxyDevice.dylib",
		"usr/lib/libTiSerialFlasher.dylib",
		"usr/local",
		"usr/share/progressui",
		"usr/standalone",
	}
	for _, p := range exact {
		if rel == p || strings.HasPrefix(rel, p+"/") {
			return true
		}
	}
	childPrefixes := []string{
		"System/Library/Extensions/",
		"System/Library/Filesystems/",
		"System/Library/Frameworks/",
		"System/Library/LaunchDaemons/",
		"System/Library/PrivateFrameworks/",
		"usr/bin/",
		"usr/sbin/",
		"usr/libexec/",
		"bin/",
		"sbin/",
	}
	for _, p := range childPrefixes {
		if strings.HasPrefix(rel, p) {
			return true
		}
	}
	if strings.HasPrefix(rel, "usr/lib/libTelephony") && strings.HasSuffix(rel, ".dylib") {
		return true
	}
	if !strings.ContainsRune(rel, '/') && strings.HasPrefix(rel, "mnt") {
		return true
	}
	return false
}

func makeTreeOwnerWritable(root string) error {
	return filepath.WalkDir(root, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.Type()&os.ModeSymlink != 0 {
			return nil
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		mode := info.Mode().Perm()
		if mode&0o200 == 0 {
			if err := os.Chmod(p, mode|0o200); err != nil {
				return err
			}
		}
		return nil
	})
}

func applyLiveExec32Manifest(bundleDir, destDir string) error {
	modes := map[string]os.FileMode{}
	mf := filepath.Join(bundleDir, "manifest.txt")
	if f, err := os.Open(mf); err == nil {
		sc := bufio.NewScanner(f)
		for sc.Scan() {
			line := strings.TrimSpace(sc.Text())
			if line == "" {
				continue
			}
			parts := strings.SplitN(line, " ", 2)
			if len(parts) != 2 {
				continue
			}
			rel, err := liveExec32SafeRelPath(parts[1])
			if err != nil {
				f.Close()
				return err
			}
			m, err := strconv.ParseUint(parts[0], 8, 32)
			if err != nil {
				f.Close()
				return fmt.Errorf("invalid mode in manifest: %q", line)
			}
			modes[rel] = os.FileMode(m & 0o777)
		}
		scanErr := sc.Err()
		f.Close()
		if scanErr != nil {
			return scanErr
		}
	}

	return filepath.WalkDir(bundleDir, func(srcPath string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(bundleDir, srcPath)
		if err != nil {
			return err
		}
		if rel == "." {
			return nil
		}
		relSlash := filepath.ToSlash(rel)
		if relSlash == "manifest.txt" || relSlash == "LICENSES.txt" {
			return nil
		}
		dstPath := filepath.Join(destDir, rel)
		if d.IsDir() {
			return os.MkdirAll(dstPath, 0o755)
		}
		if d.Type()&os.ModeSymlink != 0 {
			target, err := os.Readlink(srcPath)
			if err != nil {
				return err
			}
			if !liveExec32SymlinkSafe(destDir, dstPath, target) {
				return fmt.Errorf("unsafe symlink in LiveExec32 bundle: %s -> %s", relSlash, target)
			}
			os.Remove(dstPath)
			return os.Symlink(target, dstPath)
		}
		if err := os.MkdirAll(filepath.Dir(dstPath), 0o755); err != nil {
			return err
		}
		mode := os.FileMode(0o644)
		if m, ok := modes[relSlash]; ok {
			mode = m
		} else if info, err := d.Info(); err == nil {
			mode = info.Mode().Perm()
		}
		in, err := os.Open(srcPath)
		if err != nil {
			return err
		}
		defer in.Close()
		out, err := os.OpenFile(dstPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
		if err != nil {
			return err
		}
		if _, err := io.Copy(out, in); err != nil {
			out.Close()
			return err
		}
		if err := out.Close(); err != nil {
			return err
		}
		return os.Chmod(dstPath, mode)
	})
}

func ensureCompatSymlink(linkPath, target string) error {
	if fi, err := os.Lstat(linkPath); err == nil {
		if fi.Mode()&os.ModeSymlink != 0 {
			got, err := os.Readlink(linkPath)
			if err != nil {
				return err
			}
			if got == target {
				return nil
			}
		}
		if err := os.Remove(linkPath); err != nil {
			return err
		}
	}
	if err := os.MkdirAll(filepath.Dir(linkPath), 0o755); err != nil {
		return err
	}
	return os.Symlink(target, linkPath)
}

func assembleLiveExec32(bundleDir, img3DmgPath, destDir string) error {
	if err := verifyFileSHA256(img3DmgPath, lc32RamdiskComponentSHA256); err != nil {
		return err
	}
	absDest, err := filepath.Abs(destDir)
	if err != nil {
		return err
	}
	parent := filepath.Dir(absDest)
	if err := os.MkdirAll(parent, 0o755); err != nil {
		return err
	}
	stage := filepath.Join(parent, fmt.Sprintf(".%s.assemble.%d", filepath.Base(absDest), os.Getpid()))
	if err := os.RemoveAll(stage); err != nil {
		return err
	}
	if err := os.MkdirAll(stage, 0o755); err != nil {
		return err
	}
	defer os.RemoveAll(stage)

	rawDmg := filepath.Join(stage, ".ramdisk.raw.dmg")
	gotPayload, err := extractImg3Data(img3DmgPath, rawDmg)
	if err != nil {
		return err
	}
	if !strings.EqualFold(gotPayload, lc32RamdiskPayloadSHA256) {
		return fmt.Errorf("extracted ramdisk payload SHA-256 mismatch: got %s, want %s", gotPayload, lc32RamdiskPayloadSHA256)
	}

	dmgFile, err := os.Open(rawDmg)
	if err != nil {
		return err
	}
	disk, size, closer, err := openDiskImage(dmgFile)
	if err != nil {
		dmgFile.Close()
		return err
	}
	part, n, ok := hfsPartition(disk, size)
	if !ok {
		if closer != nil {
			closer()
		}
		dmgFile.Close()
		return errors.New("iOS 10.3.3 ramdisk has no HFS+ volume")
	}
	vol, err := openHFS(part, n)
	if err != nil {
		if closer != nil {
			closer()
		}
		dmgFile.Close()
		return err
	}
	rootFS := filepath.Join(stage, "RootFS")
	if err := vol.extractFiltered(rootFS, nil, shouldExcludeRamdiskPath); err != nil {
		if closer != nil {
			closer()
		}
		dmgFile.Close()
		return err
	}
	if closer != nil {
		closer()
	}
	dmgFile.Close()
	os.Remove(rawDmg)

	if err := makeTreeOwnerWritable(rootFS); err != nil {
		return err
	}
	if err := applyLiveExec32Manifest(bundleDir, stage); err != nil {
		return err
	}

	// Compatibility symlinks matching GuestMakefile/pack-ramdisk.sh.
	if err := ensureCompatSymlink(
		filepath.Join(rootFS, "System/Library/Frameworks/AVFoundation.framework/libAVFAudio.dylib"),
		"Frameworks/AVFAudio.framework/AVFAudio",
	); err != nil {
		return err
	}
	if err := ensureCompatSymlink(
		filepath.Join(rootFS, "usr/lib/libiconv.2.4.0.dylib"),
		"libiconv.2.dylib",
	); err != nil {
		return err
	}
	if err := ensureCompatSymlink(
		filepath.Join(rootFS, "usr/lib/libiconv.dylib"),
		"libiconv.2.4.0.dylib",
	); err != nil {
		return err
	}
	ioKitDir := filepath.Join(rootFS, "System/Library/Frameworks/IOKit.framework")
	if fi, err := os.Lstat(filepath.Join(ioKitDir, "Versions/A/IOKit")); err == nil && fi.Mode().IsRegular() {
		if err := ensureCompatSymlink(filepath.Join(ioKitDir, "Versions/Current"), "A"); err != nil {
			return err
		}
		if err := ensureCompatSymlink(filepath.Join(ioKitDir, "IOKit"), "Versions/A/IOKit"); err != nil {
			return err
		}
	}

	if _, _, err := validateLiveExec32Runtime(stage); err != nil {
		return err
	}

	backup := absDest + ".old"
	os.RemoveAll(backup)
	hadOld := false
	if _, err := os.Lstat(absDest); err == nil {
		if err := os.Rename(absDest, backup); err != nil {
			return err
		}
		hadOld = true
	}
	if err := os.Rename(stage, absDest); err != nil {
		if hadOld {
			os.Rename(backup, absDest)
		}
		return err
	}
	if hadOld {
		os.RemoveAll(backup)
	}
	return nil
}
