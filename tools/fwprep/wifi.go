// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"strings"

	"github.com/blacktop/go-plist"
	"golang.org/x/sys/unix"
)

const (
	wifiServiceID    = "dev.idroid.en0"
	scPrefsRelPath   = "private/var/preferences/SystemConfiguration/preferences.plist"
	wifiPrefsMaxSize = 16 << 20
)

var (
	errWifiNotRegular = errors.New("not a regular file")
	errWifiTooLarge   = errors.New("file exceeds size limit")
)

func wifiOpenNoFollowDir(root, rel string) (int, error) {
	fd, err := unix.Open(root, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return -1, err
	}
	for _, part := range strings.Split(rel, "/") {
		if part == "" || part == "." {
			continue
		}
		if part == ".." {
			unix.Close(fd)
			return -1, fmt.Errorf("invalid path component %q", part)
		}
		next, err := unix.Openat(fd, part, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
		unix.Close(fd)
		if err != nil {
			return -1, err
		}
		fd = next
	}
	return fd, nil
}

func wifiReadRegularAt(dirfd int, name string, maxSize int64) ([]byte, os.FileMode, error) {
	fd, err := unix.Openat(dirfd, name, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, 0, err
	}
	f := os.NewFile(uintptr(fd), name)
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return nil, 0, err
	}
	if !st.Mode().IsRegular() {
		return nil, 0, errWifiNotRegular
	}
	if st.Size() > maxSize {
		return nil, 0, errWifiTooLarge
	}
	raw, err := io.ReadAll(io.LimitReader(f, maxSize+1))
	if err != nil {
		return nil, 0, err
	}
	if int64(len(raw)) > maxSize {
		return nil, 0, errWifiTooLarge
	}
	return raw, st.Mode().Perm(), nil
}

func wifiPickCorruptNameAt(dirfd int, base string) (string, error) {
	var st unix.Stat_t
	for n := 1; ; n++ {
		name := base + ".corrupt"
		if n > 1 {
			name = fmt.Sprintf("%s.corrupt.%d", base, n)
		}
		if err := unix.Fstatat(dirfd, name, &st, unix.AT_SYMLINK_NOFOLLOW); errors.Is(err, unix.ENOENT) {
			return name, nil
		} else if err != nil {
			return "", err
		}
	}
}

func wifiWriteAtomicAt(dirfd int, name string, data []byte, perm os.FileMode) error {
	var rnd [8]byte
	if _, err := rand.Read(rnd[:]); err != nil {
		return err
	}
	tmp := "." + name + ".tmp." + hex.EncodeToString(rnd[:])
	fd, err := unix.Openat(dirfd, tmp, unix.O_WRONLY|unix.O_CREAT|unix.O_EXCL|unix.O_NOFOLLOW|unix.O_CLOEXEC, uint32(perm))
	if err != nil {
		return err
	}
	f := os.NewFile(uintptr(fd), tmp)
	if _, err := f.Write(data); err != nil {
		f.Close()
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	if err := f.Chmod(perm); err != nil {
		f.Close()
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	if err := f.Close(); err != nil {
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	if err := unix.Renameat(dirfd, tmp, dirfd, name); err != nil {
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	return nil
}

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
	dirRel := filepath.ToSlash(filepath.Dir(scPrefsRelPath))
	base := filepath.Base(scPrefsRelPath)
	dirfd, err := wifiOpenNoFollowDir(root, dirRel)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	defer unix.Close(dirfd)
	raw, perm, err := wifiReadRegularAt(dirfd, base, wifiPrefsMaxSize)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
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
			backup, pickErr := wifiPickCorruptNameAt(dirfd, base)
			if pickErr != nil {
				return fmt.Errorf("read %s: %w", scPrefsRelPath, err)
			}
			if renameErr := unix.Renameat(dirfd, base, dirfd, backup); renameErr != nil {
				return fmt.Errorf("read %s: %w", scPrefsRelPath, err)
			}
			fmt.Fprintf(os.Stderr, "fwprep: %s was zero-filled; kept as %s\n",
				scPrefsRelPath, backup)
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
		// iOS can add settings to this service between boots. Update the
		// interface identity in place and keep the other settings and names.
		svc, _ := services[wifiServiceID].(map[string]any)
		if svc == nil {
			svc = map[string]any{}
			services[wifiServiceID] = svc
			changed = true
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
		// Settings writes proxy changes to the real Wi-Fi service, not to
		// dev.idroid.en0. Mirror that service whenever it has a Proxies
		// dictionary, including the disabled dictionary Settings leaves after
		// the user clears the proxy.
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
	return wifiWriteAtomicAt(dirfd, base, out, perm)
}

// primaryServiceProxies returns the Proxies dictionary of the first real en0
// service in ServiceOrder, and whether that service has a Proxies dictionary at
// all. A disabled dictionary (no HTTPEnable) is still mirrored so clearing the
// proxy clears iDroid's service too. Missing services and services on other
// interfaces are skipped.
func primaryServiceProxies(services map[string]any, order []any) (map[string]any, bool) {
	for _, item := range order {
		id, ok := item.(string)
		if !ok || id == wifiServiceID {
			continue
		}
		svc, _ := services[id].(map[string]any)
		if svc == nil {
			continue
		}
		iface, _ := svc["Interface"].(map[string]any)
		if iface == nil || iface["DeviceName"] != "en0" {
			continue
		}
		proxies, ok := svc["Proxies"].(map[string]any)
		return proxies, ok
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
