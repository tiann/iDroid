// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/blacktop/go-plist"
)

// The device ikernel answers as (kernel/identity.h), where the root's firmware is not the
// phone's: the device tree's model, board and target type, the system version of the root,
// and the panel. A phone's root has no such file, and ikernel answers as it always has.
const identityFile = "identity"

const phoneModel = "iPhone14,7"

// The J310AP and D27AP device trees in 24B156 identify the same BCM4387
// PCIe controller and transport, but different module-instance values.
// Read that value before buildRegistry drops wlan. Match the board against
// the names of the installed radio images, without reading firmware bytes.
func padRadio(root string, dt *dtNode) (product, stepping, vendor string) {
	var module string
	for _, bus := range dt.children {
		if name, _ := bus.prop("name"); cstr(name) != "arm-io" {
			continue
		}
		for _, node := range bus.children {
			if name, _ := node.prop("name"); cstr(name) == "wlan" {
				value, _ := node.prop("module-instance")
				module = cstr(value)
				break
			}
		}
	}
	if len(module) < 2 || len(module) >= 32 || strings.IndexFunc(module, func(r rune) bool {
		return !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9')
	}) >= 0 {
		return "", "", ""
	}
	// The device tree uses lowercase. Prefer the exact spelling, revision
	// and vendor in a matching image over the mobile controller defaults.
	product = strings.ToUpper(module[:1]) + module[1:len(module)-1] + strings.ToUpper(module[len(module)-1:])
	stepping, vendor = "C2", "USI"
	dir := walkRealDirs(root, "usr", "share", "firmware", "bluetooth")
	if dir == "" {
		return
	}
	entries, _ := os.ReadDir(dir)
	best := 0
	for _, entry := range entries {
		if !entry.Type().IsRegular() || !strings.HasSuffix(entry.Name(), ".bin") {
			continue
		}
		parts := strings.Split(strings.TrimSuffix(entry.Name(), ".bin"), "_")
		chip := strings.ToUpper(parts[0])
		if len(chip) != 9 || !strings.HasPrefix(chip, "BCM4387") ||
			chip[7] < 'A' || chip[7] > 'Z' || chip[8] < '0' || chip[8] > '9' {
			continue
		}
		for i := 1; i+2 < len(parts); i++ {
			if parts[i] != "PCIE" || !strings.EqualFold(parts[i+1], module) {
				continue
			}
			for _, tag := range parts[i+2:] {
				v := strings.ToUpper(tag)
				if v != "USI" && v != "MUR" && v != "AMKOR" && v != "GEN" {
					continue
				}
				score := 1
				if chip[7:] == "C2" {
					score += 2
				}
				if v == "USI" {
					score++
				}
				if score > best {
					product, stepping, vendor, best = parts[i+1], chip[7:], v, score
				}
			}
		}
	}
	return
}

// The built-in panels, in pixels and pixels an inch, by model (Apple's published sizes).
var panels = map[string][3]int{
	// Monocular guest display, not the resolution of either physical panel.
	visionDevice:        {1920, 1080, 264},
	"HomeAccessory17,1": {1088, 1088, 220},
	"AppleTV14,1":       {3840, 2160, 160},
	"Watch7,1":          {352, 430, 326}, "Watch7,3": {352, 430, 326}, // Series 9, 41 mm
	"Watch7,2": {396, 484, 326}, "Watch7,4": {396, 484, 326}, // Series 9, 45 mm
	"Watch7,5":       {410, 502, 338},   // Ultra 2
	"MacBookAir10,1": {2560, 1600, 227}, // MacBook Air 13" M1
	// iPad mini (6th generation)
	"iPad14,1": {1488, 2266, 326}, "iPad14,2": {1488, 2266, 326},
}

// The kern.version of the systems older than the one ikernel reports by itself, by build. The
// phone's root has an identity file only for one of these.
var kernelVersions = map[string]string{
	"22G100": "Darwin Kernel Version 24.6.0: Tue Jul 15 21:54:59 PDT 2025; root:xnu-11417.140.69~16/RELEASE_ARM64_T8110",
}

// writeIdentity writes or removes the identity beside the registry in dir, which is
// System/Library/Caches/idroid of a root (or of a directory with nothing else in it).
func writeIdentity(dir string, dt *dtNode) error {
	path := filepath.Join(dir, identityFile)
	m, _ := dt.prop("model")
	model := cstr(m)
	var sv struct {
		ProductVersion      string
		ProductBuildVersion string
	}
	root := filepath.Join(dir, "../../../..")
	if b, err := os.ReadFile(filepath.Join(root, "System/Library/CoreServices/SystemVersion.plist")); err == nil {
		if _, err := plist.Unmarshal(b, &sv); err != nil {
			sv.ProductVersion, sv.ProductBuildVersion = "", ""
		}
	}
	kernel := kernelVersions[sv.ProductBuildVersion]
	if model == "" || (model == phoneModel && kernel == "") {
		if err := os.Remove(path); err != nil && !os.IsNotExist(err) {
			return err
		}
		return nil
	}
	c, _ := dt.prop("compatible")
	t, _ := dt.prop("target-type")
	lines := []string{"machine=" + model, "board=" + cstr(c), "target_type=" + cstr(t)}
	if strings.HasPrefix(model, "Watch") {
		lines = append(lines, "hostname=Apple-Watch")
	} else if model == visionDevice {
		lines = append(lines, "hostname=Apple-Vision-Pro")
	} else if model == "HomeAccessory17,1" {
		lines = append(lines, "hostname=HomeView")
	} else if strings.HasPrefix(model, "AppleTV") {
		lines = append(lines, "hostname=Apple-TV")
	} else if strings.HasPrefix(model, "Mac") {
		lines = append(lines, "hostname=Mac")
	}
	if strings.HasPrefix(model, "iPad") {
		lines = append(lines, "hostname=iPad")
	}
	if model == "iPad14,1" && sv.ProductBuildVersion == "24B156" {
		if product, step, vendor := padRadio(root, dt); product != "" {
			lines = append(lines, "bt_product="+product, "bt_step="+step, "bt_vendor="+vendor)
		}
	}
	if sv.ProductVersion != "" {
		lines = append(lines, "os_version="+sv.ProductVersion, "os_build="+sv.ProductBuildVersion)
	}
	if kernel != "" {
		lines = append(lines, "kern_version="+kernel)
	}
	if p, ok := panels[model]; ok {
		lines = append(lines, fmt.Sprintf("panel_width=%d", p[0]), fmt.Sprintf("panel_height=%d", p[1]),
			fmt.Sprintf("panel_ppi=%d", p[2]))
	}
	return writeFileAtomic(path, []byte(strings.Join(lines, "\n")+"\n"))
}
