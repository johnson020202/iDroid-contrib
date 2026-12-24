// SPDX-License-Identifier: GPL-3.0-or-later

package main

// Sparse disk images, read for "fwprep dmg" (hfs.go):
//
// A sparse bundle (.sparsebundle, UDSB) is a folder: Info.plist gives the disk's size and its
// band size, and bands/HEX holds band HEX of the disk (a band that is not there reads as
// zeros, as does the part of a band past its file's end).
//
// A sparse image (.sparseimage, UDSP) is one file: a 4 KiB header (big-endian: "sprs", the
// version, the sectors in a band, flags, the disk's sectors; from 64, the table of bands as
// they are in the file, each the disk's band number plus one, 0 past the last) and then the
// bands, in the table's order. Only the single-header layout is read (up to 1008 bands,
// 1 GiB with hdiutil's 1 MiB bands); a larger one, whose bands go on in further headers, is
// refused.

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"strconv"
	"sync"
	"syscall"

	"github.com/blacktop/go-plist"
)

const maxSparseInfoBytes = 1 << 20

type sparseBundle struct {
	root     *os.Root
	size     int64
	bandSize int64
	mu       sync.Mutex
	open     map[int64]*os.File // nil: no such band
}

// openRegularInRoot checks rel with Lstat before opening with O_NOFOLLOW|O_NONBLOCK and
// verifies the opened descriptor matches the inspected regular file. This rejects both
// external and relative in-root symlinks (os.Root.OpenFile still resolves relative in-root
// leaf symlinks even with O_NOFOLLOW) as well as FIFOs and directories.
func openRegularInRoot(root *os.Root, rel string) (*os.File, os.FileInfo, error) {
	info, err := root.Lstat(rel)
	if err != nil {
		return nil, nil, err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return nil, nil, fmt.Errorf("%s is not a regular file", rel)
	}
	f, err := root.OpenFile(rel, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, nil, err
	}
	finfo, err := f.Stat()
	if err != nil {
		_ = f.Close()
		return nil, nil, err
	}
	if !finfo.Mode().IsRegular() || !os.SameFile(info, finfo) {
		_ = f.Close()
		return nil, nil, fmt.Errorf("%s changed while opening", rel)
	}
	return f, finfo, nil
}

func openSparseBundle(dir string) (*sparseBundle, error) {
	root, err := os.OpenRoot(dir)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, errors.New("not a disk image (a folder without Info.plist)")
		}
		return nil, err
	}
	defer func() {
		if root != nil {
			_ = root.Close()
		}
	}()
	infoFile, fi, err := openRegularInRoot(root, "Info.plist")
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) {
			return nil, errors.New("not a disk image (a folder without Info.plist)")
		}
		return nil, err
	}
	if fi.Size() > maxSparseInfoBytes {
		_ = infoFile.Close()
		return nil, fmt.Errorf("Info.plist exceeds %d bytes", maxSparseInfoBytes)
	}
	raw, err := io.ReadAll(io.LimitReader(infoFile, maxSparseInfoBytes+1))
	_ = infoFile.Close()
	if err != nil {
		return nil, err
	}
	if len(raw) > maxSparseInfoBytes {
		return nil, fmt.Errorf("Info.plist exceeds %d bytes", maxSparseInfoBytes)
	}
	var info map[string]any
	if _, err := plist.Unmarshal(raw, &info); err != nil {
		return nil, fmt.Errorf("Info.plist: %w", err)
	}
	number := func(key string) int64 {
		switch v := info[key].(type) {
		case uint64:
			return int64(min(v, 1<<62))
		case int64:
			return v
		}
		return 0
	}
	kind, _ := info["diskimage-bundle-type"].(string)
	bandSize, size := number("band-size"), number("size")
	if kind != "com.apple.diskimage.sparsebundle" || bandSize <= 0 || size <= 0 {
		return nil, errors.New("not a sparse bundle")
	}
	// An encrypted bundle's token holds its keys ("encrcdsa"); a plain one's is empty.
	if fi, err := root.Lstat("token"); err == nil {
		if fi.Mode()&os.ModeSymlink != 0 || !fi.Mode().IsRegular() {
			return nil, errors.New("unsupported sparse bundle token")
		}
		if fi.Size() > 0 {
			return nil, errors.New("encrypted disk images are not supported")
		}
	} else if !errors.Is(err, fs.ErrNotExist) {
		return nil, err
	}
	if fi, err := root.Lstat("bands"); err == nil {
		if fi.Mode()&os.ModeSymlink != 0 || !fi.IsDir() {
			return nil, errors.New("sparse bundle bands is not a directory")
		}
	} else if !errors.Is(err, fs.ErrNotExist) {
		return nil, err
	}
	b := &sparseBundle{root: root, size: size, bandSize: bandSize, open: map[int64]*os.File{}}
	root = nil
	return b, nil
}

func (b *sparseBundle) Size() int64 { return b.size }

func (b *sparseBundle) Close() {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, f := range b.open {
		if f != nil {
			f.Close()
		}
	}
	clear(b.open)
	if b.root != nil {
		_ = b.root.Close()
		b.root = nil
	}
}

// sparseOpenBands is how many band files a bundle keeps open at once.
const sparseOpenBands = 64

// band is band i's file, or nil when the bundle has no such band (it reads as zeros). An
// error other than the file's absence is the read's error: zeros would be wrong data. The
// caller holds b.mu while it uses the file (another band's open may close it).
func (b *sparseBundle) band(i int64) (*os.File, error) {
	if b.root == nil {
		return nil, fs.ErrClosed
	}
	if f, ok := b.open[i]; ok {
		return f, nil
	}
	bandsInfo, err := b.root.Lstat("bands")
	if errors.Is(err, fs.ErrNotExist) {
		if len(b.open) >= sparseOpenBands {
			for k, old := range b.open {
				if old != nil {
					old.Close()
				}
				delete(b.open, k)
				break
			}
		}
		b.open[i] = nil
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if bandsInfo.Mode()&os.ModeSymlink != 0 || !bandsInfo.IsDir() {
		return nil, errors.New("sparse bundle bands is not a directory")
	}
	rel := "bands/" + strconv.FormatInt(i, 16)
	f, _, err := openRegularInRoot(b.root, rel)
	if err != nil {
		if !errors.Is(err, fs.ErrNotExist) {
			return nil, err
		}
		f = nil
	}
	if len(b.open) >= sparseOpenBands {
		for k, old := range b.open { // the workers read near each other: any one will do
			if old != nil {
				old.Close()
			}
			delete(b.open, k)
			break
		}
	}
	b.open[i] = f
	return f, nil
}

func (b *sparseBundle) ReadAt(p []byte, off int64) (int, error) {
	if off < 0 {
		return 0, errors.New("sparse bundle read at negative offset")
	}
	n := 0
	for n < len(p) {
		pos := off + int64(n)
		if pos >= b.size {
			return n, io.EOF
		}
		i, in := pos/b.bandSize, pos%b.bandSize
		k := int(min(int64(len(p)-n), b.bandSize-in, b.size-pos))
		chunk := p[n : n+k]
		got := 0
		b.mu.Lock()
		f, err := b.band(i)
		if err == nil && f != nil {
			got, err = f.ReadAt(chunk, in)
			if err == io.EOF {
				err = nil
			}
		}
		b.mu.Unlock()
		if err != nil {
			return n, err
		}
		clear(chunk[got:])
		n += k
	}
	return n, nil
}

const sparseHeader = 4096

type sparseImage struct {
	f        io.ReaderAt
	size     int64
	bandSize int64
	where    map[uint32]int64 // band -> its offset in the file
}

func isSparseImage(f io.ReaderAt) bool {
	sig := make([]byte, 4)
	_, err := f.ReadAt(sig, 0)
	return err == nil && string(sig) == "sprs"
}

func openSparseImage(f io.ReaderAt, fileSize int64) (*sparseImage, error) {
	head := make([]byte, sparseHeader)
	if _, err := f.ReadAt(head, 0); err != nil {
		return nil, err
	}
	be := binary.BigEndian
	if v := be.Uint32(head[4:]); v != 3 {
		return nil, fmt.Errorf("sparse image version %d not supported", v)
	}
	s := &sparseImage{f: f, bandSize: int64(be.Uint32(head[8:])) * 512, size: int64(be.Uint32(head[16:])) * 512,
		where: map[uint32]int64{}}
	if s.bandSize <= 0 || s.size <= 0 {
		return nil, errors.New("bad sparse image header")
	}
	slots := (sparseHeader - 64) / 4
	for k := 0; k < slots; k++ {
		id := be.Uint32(head[64+4*k:])
		if id == 0 {
			break
		}
		if k == slots-1 {
			return nil, errors.New("sparse images of more than one header are not supported")
		}
		at := sparseHeader + int64(k)*s.bandSize
		if at >= fileSize {
			return nil, errors.New("sparse image shorter than its bands")
		}
		band := id - 1
		if _, duplicate := s.where[band]; duplicate {
			return nil, fmt.Errorf("sparse image repeats band %d", band)
		}
		s.where[band] = at
	}
	return s, nil
}

func (s *sparseImage) Size() int64 { return s.size }

func (s *sparseImage) ReadAt(p []byte, off int64) (int, error) {
	if off < 0 {
		return 0, errors.New("sparse image read at negative offset")
	}
	n := 0
	for n < len(p) {
		pos := off + int64(n)
		if pos >= s.size {
			return n, io.EOF
		}
		i, in := pos/s.bandSize, pos%s.bandSize
		k := int(min(int64(len(p)-n), s.bandSize-in, s.size-pos))
		chunk := p[n : n+k]
		if at, ok := s.where[uint32(i)]; ok {
			m, err := s.f.ReadAt(chunk, at+in)
			if err != nil && err != io.EOF {
				return n, err
			}
			clear(chunk[m:])
		} else {
			clear(chunk)
		}
		n += k
	}
	return n, nil
}
