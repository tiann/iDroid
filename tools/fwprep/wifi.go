// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"flag"
	"fmt"
	"maps"
	"os"
	"path/filepath"
	"reflect"
	"strings"

	"github.com/blacktop/go-plist"
)

const (
	wifiServiceID  = "dev.idroid.en0"
	scPrefsRelPath = "private/var/preferences/SystemConfiguration/preferences.plist"
)

func wifiCmd(args []string) error {
	fl := flag.NewFlagSet("wifi", flag.ExitOnError)
	root := fl.String("root", "", "the root")
	remove := fl.Bool("remove", false, "remove the dev.idroid.en0 Wi-Fi service")
	fl.Parse(args)
	if *root == "" || fl.NArg() != 0 {
		usage()
	}
	return syncWifiService(*root, !*remove)
}

// syncWifiService registers or removes Setup:/Network/Service/dev.idroid.en0 in iOS's
// SystemConfiguration preferences.plist so wifid recognizes idroid-dns's
// State:/Network/Service/dev.idroid.en0/IPv4 as en0's primary IPv4 service.
// When another service was primary before this sync, its Proxies are copied to
// dev.idroid.en0 so IPMonitor publishes the system proxy for the service idroid-dns
// exposes. On a first boot before iOS creates preferences.plist, this is a no-op.
func syncWifiService(root string, enable bool) error {
	path := filepath.Join(root, scPrefsRelPath)
	raw, err := os.ReadFile(path)
	if err != nil {
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	doc := map[string]any{}
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		if len(raw) > 0 && allZero(raw) {
			// Zero-filled: an interrupted write (or a bad copy of the Data
			// volume) left it with no content. iOS cannot read it either, and
			// it holds nothing to keep: set it
			// aside so the system writes its defaults again, instead of
			// failing this refresh on every boot.
			if renameErr := os.Rename(path, path+".corrupt"); renameErr != nil {
				return fmt.Errorf("read %s: %w", scPrefsRelPath, err)
			}
			fmt.Fprintf(os.Stderr, "fwprep: %s was zero-filled; kept as %s.corrupt\n",
				scPrefsRelPath, filepath.Base(scPrefsRelPath))
			return nil
		}
		return fmt.Errorf("read %s: %w", scPrefsRelPath, err)
	}
	curSet, _ := doc["CurrentSet"].(string)
	if !strings.HasPrefix(curSet, "/Sets/") {
		return nil
	}
	setID := strings.TrimPrefix(curSet, "/Sets/")
	if setID == "" {
		return nil
	}
	sets, _ := doc["Sets"].(map[string]any)
	set, _ := sets[setID].(map[string]any)
	if set == nil {
		return nil
	}

	changed := false
	services, _ := doc["NetworkServices"].(map[string]any)
	if services == nil && enable {
		services = map[string]any{}
		doc["NetworkServices"] = services
		changed = true
	}
	netMap, _ := set["Network"].(map[string]any)
	if netMap == nil && enable {
		netMap = map[string]any{}
		set["Network"] = netMap
		changed = true
	}

	if enable {
		// The address this boot has, the way syncMacEthernet reads it: no file, no address.
		v, err := readMacIPv4(filepath.Dir(root), defaultMacIPv4Source)
		if err != nil {
			return err
		}
		// iOS can add settings to this service between boots. Update the
		// interface identity in place and keep the other settings and names.
		svc, _ := services[wifiServiceID].(map[string]any)
		if svc == nil {
			svc = map[string]any{}
			services[wifiServiceID] = svc
			changed = true
		}
		// A service with no IPv4 entity of its own is a service IPMonitor never configures,
		// whatever the State keys beside it say (#210), and its DHCP client cannot run here
		// (an Android app may not bind port 68, syncMacEthernet): so the address Android's
		// default network gives is written by hand, as macOS's en0 is, with a Router because
		// IPMonitor needs one to call the service routable. A service the user or iOS set up
		// is left alone; one this function wrote follows this boot's network.
		ownIPv4, _ := svc["IPv4"].(map[string]any)
		method, _ := ownIPv4["ConfigMethod"].(string)
		managed := method == "Manual" && ownIPv4[macAutoIPv4Key] == true
		if ownIPv4 == nil || managed {
			if v != nil {
				router := v.router
				if router == nil {
					router = v.addr
				}
				wantIPv4 := map[string]any{
					"ConfigMethod": "Manual",
					"Addresses":    []any{v.addr.String()},
					"SubnetMasks":  []any{v.mask.String()},
					"Router":       router.String(),
					macAutoIPv4Key: true,
				}
				if !reflect.DeepEqual(ownIPv4, wantIPv4) {
					svc["IPv4"] = wantIPv4
					changed = true
				}
			}
		}
		iface, _ := svc["Interface"].(map[string]any)
		if iface == nil {
			iface = map[string]any{}
			svc["Interface"] = iface
			changed = true
		}
		for key, value := range map[string]string{
			"DeviceName": "en0",
			"Hardware":   "AirPort",
			"Type":       "Ethernet",
		} {
			if iface[key] != value {
				iface[key] = value
				changed = true
			}
		}
		for _, entry := range []map[string]any{svc, iface} {
			if _, exists := entry["UserDefinedName"]; !exists {
				entry["UserDefinedName"] = "Wi-Fi"
				changed = true
			}
		}

		setSvc, _ := netMap["Service"].(map[string]any)
		if setSvc == nil {
			setSvc = map[string]any{}
			netMap["Service"] = setSvc
			changed = true
		}
		wantLink := map[string]any{"__LINK__": "/NetworkServices/" + wifiServiceID}
		if !reflect.DeepEqual(setSvc[wifiServiceID], wantLink) {
			setSvc[wifiServiceID] = wantLink
			changed = true
		}

		global, _ := netMap["Global"].(map[string]any)
		if global == nil {
			global = map[string]any{}
			netMap["Global"] = global
			changed = true
		}
		ipv4, _ := global["IPv4"].(map[string]any)
		if ipv4 == nil {
			ipv4 = map[string]any{}
			global["IPv4"] = ipv4
			changed = true
		}
		curOrder, _ := ipv4["ServiceOrder"].([]any)
		// Settings writes proxy changes to the real Wi-Fi service. Mirror
		// the active configuration on dev.idroid.en0 for IPMonitor.
		if proxies, found := primaryServiceProxies(services, curOrder); found &&
			!reflect.DeepEqual(svc["Proxies"], proxies) {
			svc["Proxies"] = clonePlistValue(proxies)
			changed = true
		}
		newOrder := make([]any, 0, len(curOrder)+1)
		newOrder = append(newOrder, wifiServiceID)
		for _, item := range curOrder {
			if s, ok := item.(string); ok && s == wifiServiceID {
				continue
			}
			newOrder = append(newOrder, item)
		}
		if !reflect.DeepEqual(curOrder, newOrder) {
			ipv4["ServiceOrder"] = newOrder
			changed = true
		}
	} else {
		if services != nil {
			if _, ok := services[wifiServiceID]; ok {
				delete(services, wifiServiceID)
				changed = true
			}
		}
		// The service is global. Previously active sets can still refer to
		// it even if the global entry has already been removed.
		for _, rawSet := range sets {
			set, _ := rawSet.(map[string]any)
			netMap, _ := set["Network"].(map[string]any)
			setSvc, _ := netMap["Service"].(map[string]any)
			if _, ok := setSvc[wifiServiceID]; ok {
				delete(setSvc, wifiServiceID)
				changed = true
			}
			global, _ := netMap["Global"].(map[string]any)
			ipv4, _ := global["IPv4"].(map[string]any)
			curOrder, _ := ipv4["ServiceOrder"].([]any)
			newOrder := make([]any, 0, len(curOrder))
			for _, item := range curOrder {
				if s, ok := item.(string); ok && s == wifiServiceID {
					continue
				}
				newOrder = append(newOrder, item)
			}
			if len(newOrder) != len(curOrder) {
				ipv4["ServiceOrder"] = newOrder
				changed = true
			}
		}
	}

	if !changed {
		return nil
	}
	out, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return fmt.Errorf("marshal %s: %w", scPrefsRelPath, err)
	}
	st, err := os.Stat(path)
	if err != nil {
		return err
	}
	return writeFileAtomicMode(path, out, st.Mode().Perm())
}

// Mirror the first active real en0 service. A disabled Proxies dictionary
// is still authoritative, including the protocol's own __INACTIVE__ marker.
// As in SystemConfiguration (kSCResvInactive), the marker's presence counts.
func primaryServiceProxies(services map[string]any, order []any) (map[string]any, bool) {
	var sawEn0 bool
	for _, item := range order {
		id, ok := item.(string)
		if !ok {
			// Like idroid-dns, keep the previous proxy on a malformed service order.
			return nil, false
		}
		if id == wifiServiceID {
			continue
		}
		raw, present := services[id]
		if !present {
			continue
		}
		svc, ok := raw.(map[string]any)
		if !ok {
			return nil, false
		}
		iface, validInterface := svc["Interface"].(map[string]any)
		device, validName := iface["DeviceName"].(string)
		if _, inactive := svc["__INACTIVE__"]; inactive {
			sawEn0 = sawEn0 || device == "en0"
			continue
		}
		// Match idroid-dns: skip missing fields, but do not guess which
		// service is active when a field has the wrong type.
		if (!validInterface && svc["Interface"] != nil) || (!validName && iface["DeviceName"] != nil) {
			return nil, false
		}
		if device != "en0" {
			continue
		}
		sawEn0 = true
		if raw, present := svc["Proxies"]; present {
			proxies, ok := raw.(map[string]any)
			return proxies, ok
		}
		break
	}
	if !sawEn0 {
		return nil, false
	}

	// All real en0 services are inactive or the first active one has no
	// Proxies. Disable a stale mirror without losing its other settings.
	dev, _ := services[wifiServiceID].(map[string]any)
	old, _ := dev["Proxies"].(map[string]any)
	if _, inactive := old["__INACTIVE__"]; inactive {
		return nil, false
	}
	for _, key := range []string{"HTTPEnable", "HTTPSEnable", "SOCKSEnable", "ProxyAutoConfigEnable", "ProxyAutoDiscoveryEnable"} {
		if n, _ := plistInt(old[key]); n != 0 || old[key] == true {
			disabled := maps.Clone(old)
			disabled["__INACTIVE__"] = true
			return disabled, true
		}
	}
	return nil, false
}

// clonePlistValue copies the containers in a plist value so services do not
// alias one another's dictionaries or arrays in memory before marshaling.
func clonePlistValue(value any) any {
	switch v := value.(type) {
	case map[string]any:
		out := make(map[string]any, len(v))
		for key, item := range v {
			out[key] = clonePlistValue(item)
		}
		return out
	case []any:
		out := make([]any, len(v))
		for i, item := range v {
			out[i] = clonePlistValue(item)
		}
		return out
	default:
		return value
	}
}
