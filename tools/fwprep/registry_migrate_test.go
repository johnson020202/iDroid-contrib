// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"math"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestReadRegistryRejectsSymlinkAndNonRegular(t *testing.T) {
	dir := t.TempDir()
	outside := filepath.Join(t.TempDir(), registryFile)
	tree := &regNode{name: "Root", class: "IORegistryEntry", id: 1}
	data := serializeRegistry(nodeValue(tree))
	if err := os.WriteFile(outside, data, 0o600); err != nil {
		t.Fatal(err)
	}

	// Valid regular file succeeds.
	regPath := filepath.Join(dir, registryFile)
	if err := os.WriteFile(regPath, data, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := readRegistry(regPath); err != nil {
		t.Fatalf("valid regular registry failed: %v", err)
	}

	// Leaf symlink to an outside file is rejected.
	extLink := filepath.Join(dir, "ext.bin")
	if err := os.Symlink(outside, extLink); err != nil {
		t.Fatal(err)
	}
	if _, err := readRegistry(extLink); err == nil {
		t.Fatal("readRegistry accepted symlink to outside file")
	}

	// Relative in-root leaf symlink is also rejected (not regular via Lstat).
	inLink := filepath.Join(dir, "in.bin")
	if err := os.Symlink(registryFile, inLink); err != nil {
		t.Fatal(err)
	}
	if _, err := readRegistry(inLink); err == nil {
		t.Fatal("readRegistry accepted relative in-root symlink")
	}

	// Directory path is rejected.
	subDir := filepath.Join(dir, "dir.bin")
	if err := os.Mkdir(subDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if _, err := readRegistry(subDir); err == nil {
		t.Fatal("readRegistry accepted directory")
	}

	// Empty and trailing-separator paths are rejected.
	for _, bad := range []string{"", dir + string(filepath.Separator), "."} {
		if _, err := readRegistry(bad); err == nil {
			t.Fatalf("readRegistry accepted bad path %q", bad)
		}
	}
}

func TestReadRegistryMaxEnforcesSizeBound(t *testing.T) {
	dir := t.TempDir()
	tree := &regNode{name: "Root", class: "IORegistryEntry", id: 1}
	data := serializeRegistry(nodeValue(tree))
	regPath := filepath.Join(dir, registryFile)
	if err := os.WriteFile(regPath, data, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := readRegistryMax(regPath, int64(len(data))); err != nil {
		t.Fatalf("exact size limit failed: %v", err)
	}
	_, err := readRegistryMax(regPath, int64(len(data)-1))
	if err == nil || !strings.Contains(err.Error(), "exceeds") {
		t.Fatalf("expected size-exceeded error, got %v", err)
	}
}

func TestMigrateRegistryRejectsExhaustedIDSpace(t *testing.T) {
	for _, tc := range []struct {
		name string
		id   uint64
		want bool // true if error expected
	}{
		{"max_uint64", math.MaxUint64, true},
		{"near_max", math.MaxUint64 - 5, true},
		{"normal_id", 10, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root := t.TempDir()
			dir := filepath.Join(root, registryDir)
			if err := os.MkdirAll(dir, 0o700); err != nil {
				t.Fatal(err)
			}
			pe := &regNode{name: "arm-pe", class: "AppleARMPE", id: tc.id}
			tree := &regNode{name: "Root", class: "IORegistryEntry", id: 1, children: []*regNode{pe}}
			raw := serializeRegistry(nodeValue(tree))
			if err := os.WriteFile(filepath.Join(dir, registryFile), raw, 0o600); err != nil {
				t.Fatal(err)
			}
			err := migrateRegistry(root, dir)
			if tc.want {
				if err == nil || !strings.Contains(err.Error(), "ID space exhausted") {
					t.Fatalf("expected ID exhaustion error for id=%d, got %v", tc.id, err)
				}
				return
			}
			if err != nil {
				t.Fatalf("unexpected error for id=%d: %v", tc.id, err)
			}
			got, err := readRegistry(filepath.Join(dir, registryFile))
			if err != nil {
				t.Fatalf("re-reading migrated registry failed: %v", err)
			}
			if maxRegistryID(got) <= tc.id {
				t.Fatalf("expected migrated IDs above %d, got max=%d", tc.id, maxRegistryID(got))
			}
		})
	}
}
