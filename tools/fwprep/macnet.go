// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path"
	"path/filepath"
	"reflect"
	"strings"
	"syscall"

	"github.com/blacktop/go-plist"
)

const (
	macSCPrefsRelPath  = "Library/Preferences/SystemConfiguration/preferences.plist"
	macSCPrefsMaxBytes = 16 << 20
	// Marks an en0 IPv4 configuration this file wrote, so a later boot may move it to the
	// next network's address while a configuration the user made stays theirs.
	macAutoIPv4Key = "dev.idroid.auto"
	// Records the exact DNS ServerAddresses list this file last wrote, so later boots can
	// update or clear it (e.g. when Android Private DNS becomes active) while leaving any
	// user-configured or user-edited DNS servers untouched.
	macAutoDNSKey = "dev.idroid.auto-dns"
)

// macIPv4 is the Android default network's IPv4 address, as the app's NetworkLink writes it
// beside the root before every boot (network-v4: address, mask, gateway, flags (bit 0: has-default), each 4
// bytes in network order), and its DNS servers (network-dns, one per line).
type macIPv4 struct {
	addr, mask, router net.IP
	dns                []string
}

// defaultMacIPv4Source returns the host's outbound IPv4 source address for an Internet
// destination, matching kernel/bsd_if.cpp's unconnected UDP connect probe (sends no packet).
func defaultMacIPv4Source() net.IP {
	c, err := net.Dial("udp4", "192.0.2.1:80")
	if err != nil {
		return nil
	}
	defer c.Close()
	addr, ok := c.LocalAddr().(*net.UDPAddr)
	if !ok {
		return nil
	}
	return addr.IP.To4()
}

func readMacIPv4(home string, ipv4Source func() net.IP) (*macIPv4, error) {
	raw, err := os.ReadFile(filepath.Join(home, "network-v4"))
	if err != nil {
		if os.IsNotExist(err) {
			return nil, nil
		}
		return nil, err
	}
	if len(raw)%16 != 0 {
		return nil, fmt.Errorf("network-v4 has %d trailing bytes", len(raw)%16)
	}
	var candidates []macIPv4
	for ; len(raw) >= 16; raw = raw[16:] {
		if binary.BigEndian.Uint32(raw[12:16])&1 == 0 {
			continue // an address with no default route reaches no Internet
		}
		addr := net.IP(append([]byte(nil), raw[0:4]...))
		if addr.Equal(net.IPv4zero.To4()) {
			continue
		}
		cand := macIPv4{
			addr: addr,
			mask: net.IP(append([]byte(nil), raw[4:8]...)),
		}
		if gw := net.IP(append([]byte(nil), raw[8:12]...)); !gw.Equal(net.IPv4zero.To4()) {
			cand.router = gw
		}
		candidates = append(candidates, cand)
	}
	if len(candidates) == 0 {
		return nil, nil
	}
	chosen := candidates[0]
	if len(candidates) > 1 && ipv4Source != nil {
		if src := ipv4Source(); src != nil {
			for _, cand := range candidates {
				if cand.addr.Equal(src) {
					chosen = cand
					break
				}
			}
		}
	}
	dns, err := os.ReadFile(filepath.Join(home, "network-dns"))
	if err != nil && !os.IsNotExist(err) {
		return nil, err
	}
	if err == nil {
		for _, line := range strings.Fields(string(dns)) {
			if strings.Contains(line, ":") {
				continue
			}
			if ip := net.ParseIP(line); ip != nil {
				if ip4 := ip.To4(); ip4 != nil {
					chosen.dns = append(chosen.dns, ip4.String())
				}
			}
		}
	}
	return &chosen, nil
}

// syncMacEthernet gives macOS's en0 service Android's IPv4 address by hand. Its DHCP client
// cannot run here (an Android app may not bind port 68), so en0 stays without an address and
// macOS shows no network at all, though ikernel carries its sockets over Android's own
// connection (#210). The address only has to be the one Android uses: ikernel answers for en0
// with it. A service the user set up by hand (or without an IPv4 configuration) is left
// alone; one still on DHCP, or one this function set up on an earlier boot, follows Android's
// network of this boot. DNS ownership is tracked independently of IPv4 so custom or edited
// DNS servers are preserved while auto-installed servers follow network-dns (and are cleared
// when Android Private DNS publishes an empty list). With no network at boot the file stays
// as it is.
func syncMacEthernet(root string) error {
	return syncMacEthernetWithSource(root, defaultMacIPv4Source)
}

func rejectRootSymlinkParents(guest *os.Root, relPath string) error {
	dir := path.Dir(relPath)
	if dir == "." || dir == "" {
		return nil
	}
	cur := ""
	for _, part := range strings.Split(dir, "/") {
		if part == "" || part == "." {
			continue
		}
		if cur == "" {
			cur = part
		} else {
			cur += "/" + part
		}
		fi, err := guest.Lstat(cur)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return nil
			}
			return fmt.Errorf("stat %s: %w", cur, err)
		}
		if fi.Mode()&os.ModeSymlink != 0 {
			return fmt.Errorf("%s: symlink parent %q", relPath, cur)
		}
	}
	return nil
}

func readMacSCPrefs(guest *os.Root) ([]byte, os.FileMode, bool, error) {
	if err := rejectRootSymlinkParents(guest, macSCPrefsRelPath); err != nil {
		return nil, 0, false, fmt.Errorf("read %s: %w", macSCPrefsRelPath, err)
	}
	// os.Root resolves in-root relative symlinks internally even when O_NOFOLLOW is set,
	// so verify the leaf component itself is not a symlink before opening.
	lst, err := guest.Lstat(macSCPrefsRelPath)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, 0, false, nil
		}
		return nil, 0, false, fmt.Errorf("read %s: %w", macSCPrefsRelPath, err)
	}
	if !lst.Mode().IsRegular() {
		return nil, 0, false, fmt.Errorf("read %s: not a regular file", macSCPrefsRelPath)
	}
	f, err := guest.OpenFile(macSCPrefsRelPath, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, 0, false, nil
		}
		return nil, 0, false, fmt.Errorf("read %s: %w", macSCPrefsRelPath, err)
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return nil, 0, false, err
	}
	if !st.Mode().IsRegular() {
		return nil, 0, false, fmt.Errorf("read %s: not a regular file", macSCPrefsRelPath)
	}
	raw, err := io.ReadAll(io.LimitReader(f, macSCPrefsMaxBytes+1))
	if err != nil {
		return nil, 0, false, err
	}
	if len(raw) > macSCPrefsMaxBytes {
		return nil, 0, false, fmt.Errorf("read %s: exceeds %d bytes", macSCPrefsRelPath, macSCPrefsMaxBytes)
	}
	return raw, st.Mode().Perm(), true, nil
}

// writeFileAtomicInRoot assumes offline guest preparation with a stable directory tree
// between the parent-component symlink check and the rooted rename.
func writeFileAtomicInRoot(guest *os.Root, relPath string, data []byte, mode os.FileMode) error {
	if err := rejectRootSymlinkParents(guest, relPath); err != nil {
		return err
	}
	var rnd [8]byte
	if _, err := rand.Read(rnd[:]); err != nil {
		return err
	}
	tmpRel := path.Join(path.Dir(relPath), path.Base(relPath)+".tmp-"+hex.EncodeToString(rnd[:]))
	tmp, err := guest.OpenFile(tmpRel, os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
	if err != nil {
		return err
	}
	defer guest.Remove(tmpRel)
	if err := tmp.Chmod(mode); err != nil {
		tmp.Close()
		return err
	}
	_, writeErr := tmp.Write(data)
	var syncErr error
	if writeErr == nil {
		syncErr = tmp.Sync()
	}
	closeErr := tmp.Close()
	if writeErr != nil {
		return writeErr
	}
	if syncErr != nil {
		return syncErr
	}
	if closeErr != nil {
		return closeErr
	}
	return guest.Rename(tmpRel, relPath)
}

func syncMacEthernetWithSource(root string, ipv4Source func() net.IP) error {
	guest, err := os.OpenRoot(root)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	defer guest.Close()
	raw, perm, ok, err := readMacSCPrefs(guest)
	if err != nil || !ok {
		return err
	}
	v, err := readMacIPv4(filepath.Dir(root), ipv4Source)
	if err != nil || v == nil {
		return err
	}
	doc := map[string]any{}
	format, err := plist.Unmarshal(raw, &doc)
	if err != nil {
		return fmt.Errorf("read %s: %w", macSCPrefsRelPath, err)
	}
	changed := false
	services, _ := doc["NetworkServices"].(map[string]any)
	for _, s := range services {
		svc, _ := s.(map[string]any)
		iface, _ := svc["Interface"].(map[string]any)
		if svc == nil || iface["DeviceName"] != "en0" {
			continue
		}
		ipv4, _ := svc["IPv4"].(map[string]any)
		method, _ := ipv4["ConfigMethod"].(string)
		managed := method == "Manual" && ipv4[macAutoIPv4Key] == true
		if method != "DHCP" && !managed {
			continue
		}
		want := map[string]any{
			"ConfigMethod": "Manual",
			"Addresses":    []any{v.addr.String()},
			"SubnetMasks":  []any{v.mask.String()},
			macAutoIPv4Key: true,
		}
		if v.router != nil {
			want["Router"] = v.router.String()
		}
		if !reflect.DeepEqual(ipv4, want) {
			svc["IPv4"] = want
			changed = true
		}
		if syncMacDNS(svc, v.dns) {
			changed = true
		}
	}
	if !changed {
		return nil
	}
	out, err := plist.Marshal(doc, format)
	if err != nil {
		return fmt.Errorf("marshal %s: %w", macSCPrefsRelPath, err)
	}
	return writeFileAtomicInRoot(guest, macSCPrefsRelPath, out, perm)
}

// syncMacDNS updates svc's DNS ServerAddresses only when the list is unconfigured or still
// matches the last list fwprep installed. An empty wantDNS clears fwprep-installed servers
// (for Android Private DNS) while leaving user-configured servers alone.
func syncMacDNS(svc map[string]any, wantDNS []string) bool {
	dns, _ := svc["DNS"].(map[string]any)
	rawCur, hasCurKey := dns["ServerAddresses"]
	curServers, curIsSlice := rawCur.([]any)
	autoServers, hasAuto := dns[macAutoDNSKey].([]any)
	_, hasAutoKey := dns[macAutoDNSKey]

	unconfigured := !hasCurKey || (curIsSlice && len(curServers) == 0)
	owned := hasAuto && curIsSlice && reflect.DeepEqual(curServers, autoServers)

	if !unconfigured && !owned {
		// User owns ServerAddresses (either pre-existing on DHCP or edited since last boot).
		// Drop any stale ownership marker without touching ServerAddresses.
		if hasAutoKey {
			delete(dns, macAutoDNSKey)
			return true
		}
		return false
	}

	if len(wantDNS) == 0 {
		if dns == nil {
			return false
		}
		changed := false
		if owned {
			delete(dns, "ServerAddresses")
			changed = true
		}
		if hasAutoKey {
			delete(dns, macAutoDNSKey)
			changed = true
		}
		return changed
	}

	if dns == nil {
		dns = map[string]any{}
		svc["DNS"] = dns
	}
	servers := make([]any, len(wantDNS))
	marker := make([]any, len(wantDNS))
	for i, d := range wantDNS {
		servers[i] = d
		marker[i] = d
	}
	if reflect.DeepEqual(dns["ServerAddresses"], servers) && reflect.DeepEqual(dns[macAutoDNSKey], marker) {
		return false
	}
	dns["ServerAddresses"] = servers
	dns[macAutoDNSKey] = marker
	return true
}
