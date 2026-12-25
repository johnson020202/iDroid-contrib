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

// containerInspectAt opens name under dirfd with O_NOFOLLOW and O_NONBLOCK so a
// symlink or FIFO can never escape dirfd or block fwprep. It reports whether the
// entry is a regular file, its byte count, and whether every byte read was zero.
func containerInspectAt(dirfd int, name string) (regular bool, size int64, zeroOnly bool, err error) {
	fd, err := unix.Openat(dirfd, name, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return false, 0, true, nil
		}
		if errors.Is(err, unix.ELOOP) {
			return false, 0, false, nil
		}
		return false, 0, false, err
	}
	f := os.NewFile(uintptr(fd), name)
	defer f.Close()
	finfo, err := f.Stat()
	if err != nil {
		return false, 0, false, err
	}
	if !finfo.Mode().IsRegular() {
		return false, 0, false, nil
	}
	if finfo.Size() == 0 {
		return true, 0, true, nil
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

func isZeroFilledRegularFileAt(dirfd int, name string) (bool, error) {
	regular, size, zeroOnly, err := containerInspectAt(dirfd, name)
	if err != nil {
		return false, err
	}
	return regular && size > 0 && zeroOnly, nil
}

// hasRecoverableTransactionSidecarAt reports whether a database under dirfd has a
// -wal or -journal file that could allow SQLite to recover committed pages (e.g. a
// valid WAL holding page 1 after an interrupted checkpoint, or a hot rollback
// journal). Any existing non-zero or non-regular -wal/-journal fails closed and
// preserves the database.
func hasRecoverableTransactionSidecarAt(dirfd int, name string) (bool, error) {
	var st unix.Stat_t
	for _, s := range sqliteRecoverySidecars {
		sidecar := name + s
		if err := unix.Fstatat(dirfd, sidecar, &st, unix.AT_SYMLINK_NOFOLLOW); err != nil {
			if errors.Is(err, unix.ENOENT) {
				continue
			}
			return true, err
		}
		if st.Mode&unix.S_IFMT != unix.S_IFREG {
			return true, nil
		}
		if st.Size == 0 {
			continue
		}
		regular, _, zeroOnly, err := containerInspectAt(dirfd, sidecar)
		if err != nil {
			return true, err
		}
		if !regular || !zeroOnly {
			return true, nil
		}
	}
	return false, nil
}

func pickCorruptSuffixAt(dirfd int, names []string) (string, error) {
	var st unix.Stat_t
	for n := 1; ; n++ {
		suffix := ".corrupt"
		if n > 1 {
			suffix = fmt.Sprintf(".corrupt.%d", n)
		}
		taken := false
		for _, name := range names {
			if err := unix.Fstatat(dirfd, name+suffix, &st, unix.AT_SYMLINK_NOFOLLOW); err == nil {
				taken = true
				break
			} else if !errors.Is(err, unix.ENOENT) {
				return "", err
			}
		}
		if !taken {
			return suffix, nil
		}
	}
}

func quarantineZeroedContainerDBAt(dirfd int, relDir, name string) error {
	zeroed, err := isZeroFilledRegularFileAt(dirfd, name)
	if err != nil || !zeroed {
		return err
	}
	recoverable, err := hasRecoverableTransactionSidecarAt(dirfd, name)
	if err != nil || recoverable {
		return err
	}
	targets := []string{name}
	var st unix.Stat_t
	for _, s := range sqliteSidecarSuffixes {
		sidecar := name + s
		if err := unix.Fstatat(dirfd, sidecar, &st, unix.AT_SYMLINK_NOFOLLOW); err != nil {
			if errors.Is(err, unix.ENOENT) {
				continue
			}
			return err
		}
		if st.Mode&unix.S_IFMT == unix.S_IFREG {
			targets = append(targets, sidecar)
		}
	}
	suffix, err := pickCorruptSuffixAt(dirfd, targets)
	if err != nil {
		return err
	}

	// Move sidecars BEFORE committing the main-file rename. If fwprep is interrupted
	// between renames, the zero-filled main file stays at its live path so the next
	// boot retries and completes the quarantine without stranding live sidecars.
	movedSidecars := make([]string, 0, len(targets)-1)
	rollback := func() {
		for i := len(movedSidecars) - 1; i >= 0; i-- {
			s := movedSidecars[i]
			_ = unix.Renameat(dirfd, s+suffix, dirfd, s)
		}
	}
	for _, sidecar := range targets[1:] {
		if err := unix.Renameat(dirfd, sidecar, dirfd, sidecar+suffix); err != nil {
			if errors.Is(err, unix.ENOENT) {
				continue
			}
			rollback()
			return err
		}
		movedSidecars = append(movedSidecars, sidecar)
	}
	if err := unix.Renameat(dirfd, name, dirfd, name+suffix); err != nil {
		rollback()
		return err
	}
	fmt.Fprintf(os.Stderr, "fwprep: %s was zero-filled; kept as %s\n",
		relDir+"/"+name, name+suffix)
	return nil
}

// containerOpenNoFollowDir opens relDir under root without crossing any symlink,
// returning (fd, true, nil) when it exists as a real directory.
func containerOpenNoFollowDir(root, relDir string) (int, bool, error) {
	fd, err := unix.Open(root, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) || errors.Is(err, unix.ENOTDIR) {
			return -1, false, nil
		}
		return -1, false, err
	}
	for _, part := range strings.Split(relDir, "/") {
		if part == "" || part == "." {
			continue
		}
		if part == ".." {
			unix.Close(fd)
			return -1, false, fmt.Errorf("invalid path component %q", part)
		}
		next, err := unix.Openat(fd, part, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
		unix.Close(fd)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) || errors.Is(err, unix.ELOOP) || errors.Is(err, unix.ENOTDIR) {
				return -1, false, nil
			}
			return -1, false, err
		}
		fd = next
	}
	return fd, true, nil
}

func quarantineZeroedContainerDBs(root string) error {
	var failed []error
	for _, relDir := range containerManagerDBDirs {
		dirfd, ok, err := containerOpenNoFollowDir(root, relDir)
		if err != nil {
			failed = append(failed, err)
			continue
		}
		if !ok {
			continue
		}
		dupFD, err := unix.Dup(dirfd)
		if err != nil {
			unix.Close(dirfd)
			failed = append(failed, err)
			continue
		}
		dirFile := os.NewFile(uintptr(dupFD), relDir)
		entries, err := dirFile.ReadDir(-1)
		dirFile.Close()
		if err != nil {
			unix.Close(dirfd)
			failed = append(failed, err)
			continue
		}
		for _, ent := range entries {
			if !isSQLiteDBName(ent.Name()) {
				continue
			}
			if err := quarantineZeroedContainerDBAt(dirfd, relDir, ent.Name()); err != nil {
				failed = append(failed, err)
			}
		}
		unix.Close(dirfd)
	}
	return errors.Join(failed...)
}
