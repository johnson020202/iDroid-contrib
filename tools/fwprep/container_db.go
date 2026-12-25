// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"strings"

	"golang.org/x/sys/unix"
)

// After an unexpected reboot or kernel panic during an earlier boot (#1200, #2492),
// host filesystems can leave containermanagerd's SQLite database (references.sqlite3)
// with its allocated size intact but every byte zeroed. SQLite rejects a non-empty
// all-zero file with SQLITE_NOTADB (err = 26), causing containermanagerd to abort in
// an infinite loop on every subsequent boot.
//
// quarantineZeroedContainerDBs (`fwprep job`, before every boot) checks only
// MobileContainerManager's database directories and moves strictly zero-filled,
// non-empty SQLite files (along with any non-recoverable -wal/-shm/-journal sidecars)
// aside as .corrupt (or .corrupt.2, ...) so containermanagerd can initialize a fresh
// database on boot. Valid databases, 0-byte files, symlinks, non-zero damaged files,
// and any database accompanied by a non-zero -wal or -journal (which may hold
// recoverable committed SQLite transactions) are left untouched.
var containerManagerDBDirs = []string{
	"private/var/mobile/Library/MobileContainerManager",
	"private/var/containers/Library/MobileContainerManager",
	"private/var/root/Library/MobileContainerManager",
	"private/var/db/MobileContainerManager",
}

var sqliteSidecarSuffixes = []string{"-wal", "-shm", "-journal"}
var sqliteRecoverySidecars = []string{"-wal", "-journal"}

func isSQLiteDBName(name string) bool {
	return strings.HasSuffix(name, ".sqlite3") ||
		strings.HasSuffix(name, ".sqlite") ||
		strings.HasSuffix(name, ".db")
}

const (
	containerDirOpenFlags  = unix.O_RDONLY | unix.O_DIRECTORY | unix.O_NOFOLLOW | unix.O_NONBLOCK | unix.O_CLOEXEC
	containerFileOpenFlags = unix.O_RDONLY | unix.O_NOFOLLOW | unix.O_NONBLOCK | unix.O_CLOEXEC
)

func lstatAt(dirfd int, name string) (unix.Stat_t, bool, error) {
	var st unix.Stat_t
	err := unix.Fstatat(dirfd, name, &st, unix.AT_SYMLINK_NOFOLLOW)
	if err != nil {
		if errors.Is(err, unix.ENOENT) {
			return st, false, nil
		}
		return st, false, err
	}
	return st, true, nil
}

func isRegularStat(st unix.Stat_t) bool {
	return uint32(st.Mode)&unix.S_IFMT == unix.S_IFREG
}

// inspectRegularFile checks name within dirfd without following symlinks or blocking on
// FIFOs. It reports whether the entry is a regular file, its byte count, and whether
// every byte read was zero.
func inspectRegularFile(dirfd int, name string) (regular bool, size int64, zeroOnly bool, err error) {
	st, exists, err := lstatAt(dirfd, name)
	if err != nil {
		return false, 0, false, err
	}
	if !exists {
		return false, 0, true, nil
	}
	if !isRegularStat(st) {
		return false, 0, false, nil
	}
	if st.Size == 0 {
		return true, 0, true, nil
	}
	fd, err := unix.Openat(dirfd, name, containerFileOpenFlags, 0)
	if err != nil {
		if errors.Is(err, unix.ELOOP) || errors.Is(err, unix.ENOENT) {
			return false, 0, errors.Is(err, unix.ENOENT), nil
		}
		return false, 0, false, err
	}
	f := os.NewFile(uintptr(fd), name)
	defer f.Close()
	var fst unix.Stat_t
	if err := unix.Fstat(fd, &fst); err != nil {
		return false, 0, false, err
	}
	if fst.Dev != st.Dev || fst.Ino != st.Ino || !isRegularStat(fst) {
		return false, 0, false, nil
	}
	buf := make([]byte, 32*1024)
	var total int64
	for {
		n, rerr := f.Read(buf)
		if n > 0 {
			total += int64(n)
			if !allZero(buf[:n]) {
				return true, total, false, nil
			}
		}
		if errors.Is(rerr, io.EOF) {
			return true, total, true, nil
		}
		if rerr != nil {
			return false, 0, false, rerr
		}
	}
}

func isZeroFilledRegularFile(dirfd int, name string) (bool, error) {
	regular, size, zeroOnly, err := inspectRegularFile(dirfd, name)
	if err != nil {
		return false, err
	}
	return regular && size > 0 && zeroOnly, nil
}

// hasRecoverableTransactionSidecar reports whether a database has a -wal or -journal
// file that could allow SQLite to recover committed pages (e.g. a valid WAL holding
// page 1 after an interrupted checkpoint, or a hot rollback journal). Any existing
// non-zero or non-regular -wal/-journal fails closed and preserves the database.
func hasRecoverableTransactionSidecar(dirfd int, dbName string) (bool, error) {
	for _, s := range sqliteRecoverySidecars {
		sidecar := dbName + s
		st, exists, err := lstatAt(dirfd, sidecar)
		if err != nil {
			return true, err
		}
		if !exists {
			continue
		}
		if !isRegularStat(st) {
			return true, nil
		}
		if st.Size == 0 {
			continue
		}
		regular, _, zeroOnly, err := inspectRegularFile(dirfd, sidecar)
		if err != nil {
			return true, err
		}
		if !regular || !zeroOnly {
			return true, nil
		}
	}
	return false, nil
}

func pickCorruptSuffix(dirfd int, names []string) (string, error) {
	for n := 1; ; n++ {
		suffix := ".corrupt"
		if n > 1 {
			suffix = fmt.Sprintf(".corrupt.%d", n)
		}
		taken := false
		for _, p := range names {
			_, exists, err := lstatAt(dirfd, p+suffix)
			if err != nil {
				return "", err
			}
			if exists {
				taken = true
				break
			}
		}
		if !taken {
			return suffix, nil
		}
	}
}

func restoreMovedSidecars(dirfd int, movedSidecars []string, suffix string) {
	for i := len(movedSidecars) - 1; i >= 0; i-- {
		s := movedSidecars[i]
		// Prefer Linkat+Unlinkat so rollback cannot clobber a newly created file at s.
		if err := unix.Linkat(dirfd, s+suffix, dirfd, s, 0); err == nil {
			_ = unix.Unlinkat(dirfd, s+suffix, 0)
		}
	}
}

func quarantineZeroedContainerDB(dirfd int, relDir, name string) error {
	zeroed, err := isZeroFilledRegularFile(dirfd, name)
	if err != nil || !zeroed {
		return err
	}
	recoverable, err := hasRecoverableTransactionSidecar(dirfd, name)
	if err != nil || recoverable {
		return err
	}
	targets := []string{name}
	for _, s := range sqliteSidecarSuffixes {
		sidecar := name + s
		st, exists, err := lstatAt(dirfd, sidecar)
		if err != nil {
			return err
		}
		if !exists {
			continue
		}
		if isRegularStat(st) {
			targets = append(targets, sidecar)
		}
	}
	suffix, err := pickCorruptSuffix(dirfd, targets)
	if err != nil {
		return err
	}

	// Move sidecars BEFORE committing the main-file rename. If fwprep is interrupted
	// between renames, the zero-filled main file stays at its live path so the next
	// boot retries and completes the quarantine without stranding live sidecars.
	movedSidecars := make([]string, 0, len(targets)-1)
	for _, sidecar := range targets[1:] {
		if err := unix.Renameat(dirfd, sidecar, dirfd, sidecar+suffix); err != nil {
			if errors.Is(err, unix.ENOENT) {
				continue
			}
			restoreMovedSidecars(dirfd, movedSidecars, suffix)
			return err
		}
		movedSidecars = append(movedSidecars, sidecar)
	}
	if err := unix.Renameat(dirfd, name, dirfd, name+suffix); err != nil {
		restoreMovedSidecars(dirfd, movedSidecars, suffix)
		return err
	}
	fmt.Fprintf(os.Stderr, "fwprep: %s was zero-filled; kept as %s\n",
		relDir+"/"+name, name+suffix)
	return nil
}

// openRealDirWithin opens relDir under guestFD without crossing any symlink or
// non-directory and without blocking on FIFOs.
func openRealDirWithin(guestFD int, relDir string) (int, bool, error) {
	cur := guestFD
	closeCur := false
	for _, part := range strings.Split(relDir, "/") {
		if part == "" {
			continue
		}
		next, err := unix.Openat(cur, part, containerDirOpenFlags, 0)
		if closeCur {
			_ = unix.Close(cur)
		}
		if err != nil {
			if errors.Is(err, unix.ENOENT) || errors.Is(err, unix.ELOOP) || errors.Is(err, unix.ENOTDIR) {
				return -1, false, nil
			}
			return -1, false, err
		}
		cur = next
		closeCur = true
	}
	if !closeCur {
		return -1, false, nil
	}
	return cur, true, nil
}

func quarantineZeroedContainerDBs(root string) error {
	// Do not pass O_NOFOLLOW on root itself so symlinked host prefixes (e.g. /var ->
	// /private/var) keep working while O_DIRECTORY|O_NONBLOCK rejects FIFOs safely.
	guestFD, err := unix.Open(root, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		if errors.Is(err, unix.ENOENT) {
			return nil
		}
		return err
	}
	defer unix.Close(guestFD)

	var failed []error
	for _, relDir := range containerManagerDBDirs {
		dirfd, ok, err := openRealDirWithin(guestFD, relDir)
		if err != nil {
			failed = append(failed, err)
			continue
		}
		if !ok {
			continue
		}
		readFD, err := unix.Openat(dirfd, ".", containerDirOpenFlags, 0)
		if err != nil {
			_ = unix.Close(dirfd)
			failed = append(failed, err)
			continue
		}
		d := os.NewFile(uintptr(readFD), relDir)
		entries, err := d.ReadDir(-1)
		_ = d.Close()
		if err != nil {
			_ = unix.Close(dirfd)
			failed = append(failed, err)
			continue
		}
		for _, ent := range entries {
			if !isSQLiteDBName(ent.Name()) {
				continue
			}
			if err := quarantineZeroedContainerDB(dirfd, relDir, ent.Name()); err != nil {
				failed = append(failed, err)
			}
		}
		_ = unix.Close(dirfd)
	}
	return errors.Join(failed...)
}
