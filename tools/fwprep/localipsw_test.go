// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"archive/zip"
	"bytes"
	"io"
	"math"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLocalIPSW(t *testing.T) {
	for _, device := range []string{phoneDevice, "Watch7,1", "iPad14,1", macDevice} {
		t.Run(device, func(t *testing.T) { testLocalIPSW(t, firmwares[device].members()) })
	}
}

func testLocalIPSW(t *testing.T, localMembers []ipswMember) {
	for i := range localMembers {
		localMembers[i].size = 3
	}
	build := func(compressed bool, duplicate bool) []byte {
		var b bytes.Buffer
		w := zip.NewWriter(&b)
		for i, m := range localMembers {
			method := uint16(zip.Store)
			if i == 0 || compressed {
				method = zip.Deflate
			}
			f, e := w.CreateHeader(&zip.FileHeader{Name: m.name, Method: method})
			if e != nil {
				t.Fatal(e)
			}
			f.Write([]byte("abc"))
		}
		if duplicate {
			f, _ := w.Create(localMembers[0].name)
			f.Write([]byte("abc"))
		}
		if e := w.Close(); e != nil {
			t.Fatal(e)
		}
		return b.Bytes()
	}
	raw := build(false, false)
	a, e := parseLocalIPSW(bytes.NewReader(raw), int64(len(raw)), localMembers)
	if e != nil {
		t.Fatal(e)
	}
	tree, e := a.tree()
	if e != nil || string(tree) != "abc" {
		t.Fatal(tree, e)
	}
	r, n, e := a.section(localMembers[1].name)
	if e != nil || n != 3 {
		t.Fatal(n, e)
	}
	b := make([]byte, 3)
	if _, e = r.ReadAt(b, 0); e != nil || string(b) != "abc" {
		t.Fatal(b, e)
	}
	if _, e = r.ReadAt(b, 3); e != io.EOF {
		t.Fatal(e)
	}
	// Corrupt the device tree CRC in the central directory, not an AEA member:
	// AEA integrity is checked by the decryptor during installation.
	a.members[localMembers[0].name].CRC32 ^= 1
	if _, e = a.tree(); e == nil {
		t.Fatal("device tree CRC corruption accepted")
	}
	for _, bad := range [][]byte{build(true, false), build(false, true)} {
		if _, e = parseLocalIPSW(bytes.NewReader(bad), int64(len(bad)), localMembers); e == nil {
			t.Fatal("invalid archive accepted")
		}
	}
}

func TestLocalIPSWHardening(t *testing.T) {
	var empty bytes.Buffer
	zw := zip.NewWriter(&empty)
	if w, err := zw.Create("dt"); err != nil {
		t.Fatal(err)
	} else if _, err := w.Write([]byte("payload")); err != nil {
		t.Fatal(err)
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	raw := empty.Bytes()

	if _, err := parseLocalIPSW(bytes.NewReader(raw), int64(len(raw)), nil); err == nil {
		t.Fatal("empty members list unexpectedly accepted")
	}
	if _, err := parseLocalIPSW(bytes.NewReader(raw), int64(len(raw)), []ipswMember{{name: "dt", size: math.MaxUint64}}); err == nil || !strings.Contains(err.Error(), "exceeds max size") {
		t.Fatalf("expected max-size error for oversized member, got %v", err)
	}
	if _, err := (&localIPSW{tree_: "missing"}).tree(); err == nil {
		t.Fatal("missing device tree member unexpectedly succeeded")
	}

	a, err := parseLocalIPSW(bytes.NewReader(raw), int64(len(raw)), []ipswMember{{name: "dt", size: 7}})
	if err != nil {
		t.Fatal(err)
	}

	dir := t.TempDir()
	origSize := a.members["dt"].UncompressedSize64
	a.members["dt"].UncompressedSize64 = math.MaxUint64
	if err := a.extractFile("dt", filepath.Join(dir, "oversized")); err == nil || !strings.Contains(err.Error(), "exceeds max size") {
		t.Fatalf("expected max-size error from extractFile, got %v", err)
	}
	if _, err := a.tree(); err == nil || !strings.Contains(err.Error(), "exceeds max size") {
		t.Fatalf("expected max-size error from tree, got %v", err)
	}
	a.members["dt"].UncompressedSize64 = origSize
	sentinel := filepath.Join(t.TempDir(), "sentinel")
	if err := os.WriteFile(sentinel, []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}
	dstLink := filepath.Join(dir, "dt-link")
	if err := os.Symlink(sentinel, dstLink); err != nil {
		t.Fatal(err)
	}
	if err := a.extractFile("dt", dstLink); err != nil {
		t.Fatalf("extractFile over symlink failed: %v", err)
	}
	if fi, err := os.Lstat(dstLink); err != nil || !fi.Mode().IsRegular() {
		t.Fatalf("dstLink is not a regular file after extractFile: %v %v", fi, err)
	}
	if got, err := os.ReadFile(sentinel); err != nil || string(got) != "keep" {
		t.Fatalf("sentinel modified: %q %v", got, err)
	}
	if got, err := os.ReadFile(dstLink); err != nil || string(got) != "payload" {
		t.Fatalf("extracted content mismatch: %q %v", got, err)
	}

	dstDir := filepath.Join(dir, "existing-dir")
	if err := os.Mkdir(dstDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := a.extractFile("dt", dstDir); err == nil {
		t.Fatal("extractFile unexpectedly succeeded on existing directory")
	}
	if fi, err := os.Lstat(dstDir); err != nil || !fi.IsDir() {
		t.Fatalf("existing directory altered: %v %v", fi, err)
	}
}
