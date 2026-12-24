// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"os"
	"path"
	"strings"
	"syscall"

	"github.com/blacktop/go-plist"
	"golang.org/x/sys/unix"
)

// AirPlay 2 times a HomePod's audio session with an 802.1AS (gPTP) network clock, which
// needs the kernel's IOTimeSync services. ikernel has none, so the session's upgrade for
// audio fails in "Failed to set up senderNetworkClock". AirPlaySender reads
// forceAirPlay2NTP (APSSettings, com.apple.airplay) in endpoint_getPreferredNetworkClockType
// and then times the same AirPlay 2 session over NTP. The real-time audio path also needs
// the code patch to rtPTPClockServer in cache.go. A value the user has set is kept.
const (
	airplayClockKey      = "forceAirPlay2NTP"
	airplayPrefsRelPath  = "private/var/mobile/Library/Preferences/com.apple.airplay.plist"
	airplayPrefsMaxBytes = 16 << 20
)

func airplayParentChain(relPath string) ([]string, error) {
	if relPath == "" || strings.HasPrefix(relPath, "/") || strings.Contains(relPath, "\\") {
		return nil, fmt.Errorf("invalid guest airplay path %q", relPath)
	}
	parts := strings.Split(relPath, "/")
	for _, p := range parts {
		if p == "" || p == "." || p == ".." {
			return nil, fmt.Errorf("invalid guest airplay path %q", relPath)
		}
	}
	parents := make([]string, 0, len(parts)-1)
	cur := ""
	for _, p := range parts[:len(parts)-1] {
		if cur == "" {
			cur = p
		} else {
			cur += "/" + p
		}
		parents = append(parents, cur)
	}
	return parents, nil
}

// airplayCheckNoSymlink inspects every parent directory and the leaf inside guest with
// Lstat so neither external nor relative in-root symlinks are followed (os.Root.OpenFile
// still resolves relative in-root leaf symlinks even with O_NOFOLLOW).
func airplayCheckNoSymlink(guest *os.Root, relPath string, allowMissing bool) (os.FileInfo, error) {
	parents, err := airplayParentChain(relPath)
	if err != nil {
		return nil, err
	}
	for _, dir := range parents {
		info, err := guest.Lstat(dir)
		if err != nil {
			if os.IsNotExist(err) && allowMissing {
				return nil, nil
			}
			return nil, err
		}
		if info.Mode()&os.ModeSymlink != 0 {
			return nil, fmt.Errorf("refusing symlink directory %s", dir)
		}
		if !info.IsDir() {
			return nil, fmt.Errorf("path component is not a directory: %s", dir)
		}
	}
	info, err := guest.Lstat(relPath)
	if err != nil {
		if os.IsNotExist(err) && allowMissing {
			return nil, nil
		}
		return nil, err
	}
	if info.Mode()&os.ModeSymlink != 0 {
		return nil, fmt.Errorf("refusing symlink %s", relPath)
	}
	return info, nil
}

func airplayMkdirAllInRoot(guest *os.Root, relDir string, perm os.FileMode) error {
	dirs, err := airplayParentChain(relDir + "/_")
	if err != nil {
		return err
	}
	for _, dir := range dirs {
		info, err := guest.Lstat(dir)
		if err != nil {
			if !os.IsNotExist(err) {
				return err
			}
			if mkErr := guest.Mkdir(dir, perm); mkErr != nil && !os.IsExist(mkErr) {
				return mkErr
			}
			info, err = guest.Lstat(dir)
			if err != nil {
				return err
			}
		}
		if info.Mode()&os.ModeSymlink != 0 {
			return fmt.Errorf("refusing symlink directory %s", dir)
		}
		if !info.IsDir() {
			return fmt.Errorf("path component is not a directory: %s", dir)
		}
	}
	return nil
}

func airplayReadPrefsInRoot(guest *os.Root) (raw []byte, perm os.FileMode, xattrs map[string][]byte, exists bool, err error) {
	info, err := airplayCheckNoSymlink(guest, airplayPrefsRelPath, false)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, 0, nil, false, nil
		}
		return nil, 0, nil, false, err
	}
	if !info.Mode().IsRegular() {
		return nil, 0, nil, false, fmt.Errorf("airplay preferences is not a regular file: %s", airplayPrefsRelPath)
	}
	if info.Size() > airplayPrefsMaxBytes {
		return nil, 0, nil, false, fmt.Errorf("airplay preferences exceeds %d bytes: %s", airplayPrefsMaxBytes, airplayPrefsRelPath)
	}
	f, err := guest.OpenFile(airplayPrefsRelPath, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, 0, nil, false, nil
		}
		return nil, 0, nil, false, err
	}
	defer f.Close()
	finfo, err := f.Stat()
	if err != nil {
		return nil, 0, nil, false, err
	}
	if !finfo.Mode().IsRegular() || !os.SameFile(info, finfo) {
		return nil, 0, nil, false, fmt.Errorf("airplay preferences changed while opening: %s", airplayPrefsRelPath)
	}
	xattrs = readGuestMetaXattrs(int(f.Fd()))
	perm = finfo.Mode().Perm()
	raw, err = io.ReadAll(io.LimitReader(f, airplayPrefsMaxBytes+1))
	if err != nil {
		return nil, 0, nil, false, err
	}
	if len(raw) > airplayPrefsMaxBytes {
		return nil, 0, nil, false, fmt.Errorf("airplay preferences exceeds %d bytes: %s", airplayPrefsMaxBytes, airplayPrefsRelPath)
	}
	return raw, perm, xattrs, true, nil
}

// airplayWriteAtomicInRoot writes data to a random sibling temporary file and renames it
// into place inside the pinned guest root. Assumes offline guest preparation.
func airplayWriteAtomicInRoot(guest *os.Root, relPath string, data []byte, existing bool, perm os.FileMode, xattrs map[string][]byte) error {
	info, err := airplayCheckNoSymlink(guest, relPath, true)
	if err != nil {
		return err
	}
	if info != nil && !info.Mode().IsRegular() {
		return fmt.Errorf("airplay preferences is not a regular file: %s", relPath)
	}
	dir := path.Dir(relPath)
	var (
		tmpRel string
		tmp    *os.File
	)
	for range 16 {
		var rnd [8]byte
		if _, err := rand.Read(rnd[:]); err != nil {
			return err
		}
		tmpRel = path.Join(dir, fmt.Sprintf(".com.apple.airplay-%x.tmp", rnd))
		tmp, err = guest.OpenFile(tmpRel, os.O_CREATE|os.O_EXCL|os.O_WRONLY|syscall.O_NOFOLLOW, 0o644)
		if err == nil {
			break
		}
		if !os.IsExist(err) {
			return err
		}
	}
	if tmp == nil {
		return errors.New("could not create temporary airplay preferences file")
	}
	cleanup := true
	defer func() {
		if cleanup {
			_ = guest.Remove(tmpRel)
		}
	}()
	if existing {
		if err := tmp.Chmod(perm); err != nil {
			_ = tmp.Close()
			return err
		}
		for name, val := range xattrs {
			if err := unix.Fsetxattr(int(tmp.Fd()), name, val, 0); err != nil &&
				err != unix.ENOTSUP && err != unix.EOPNOTSUPP && err != unix.ENOSYS {
				_ = tmp.Close()
				return err
			}
		}
	}
	if n, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return err
	} else if n != len(data) {
		_ = tmp.Close()
		return io.ErrShortWrite
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if info, err := airplayCheckNoSymlink(guest, relPath, true); err != nil {
		return err
	} else if info != nil && !info.Mode().IsRegular() {
		return fmt.Errorf("airplay preferences is not a regular file: %s", relPath)
	}
	if err := guest.Rename(tmpRel, relPath); err != nil {
		return err
	}
	cleanup = false
	return nil
}

func seedAirPlayClock(root string) error {
	guest, err := os.OpenRoot(root)
	if err != nil {
		if !os.IsNotExist(err) {
			return err
		}
		if mkErr := os.MkdirAll(root, 0o755); mkErr != nil {
			return mkErr
		}
		guest, err = os.OpenRoot(root)
		if err != nil {
			return err
		}
	}
	defer guest.Close()

	raw, perm, xattrs, exists, err := airplayReadPrefsInRoot(guest)
	if err != nil {
		return err
	}
	prefs := map[string]any{}
	if exists {
		// Leave files that cannot be read as a dictionary untouched so existing
		// preferences are never discarded.
		if _, err := plist.Unmarshal(raw, &prefs); err != nil {
			return fmt.Errorf("%s: %v", airplayPrefsRelPath, err)
		}
		if prefs == nil {
			return fmt.Errorf("%s: not a dictionary", airplayPrefsRelPath)
		}
		if _, ok := prefs[airplayClockKey]; ok {
			return nil
		}
	}
	prefs[airplayClockKey] = 1
	data, err := plist.Marshal(prefs, plist.BinaryFormat)
	if err != nil {
		return err
	}
	if err := airplayMkdirAllInRoot(guest, path.Dir(airplayPrefsRelPath), 0o755); err != nil {
		return err
	}
	return airplayWriteAtomicInRoot(guest, airplayPrefsRelPath, data, exists, perm, xattrs)
}
