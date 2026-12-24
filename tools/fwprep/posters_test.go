// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestQuarantineBrokenPosters(t *testing.T) {
	root := t.TempDir()
	store := filepath.Join(root, "private/var/mobile/Library/Application Support",
		"PRBPosterExtensionDataStore/61/Extensions")
	config := func(provider, uuid, role, id string) string {
		dir := filepath.Join(store, provider, "configurations", uuid)
		if err := os.MkdirAll(filepath.Join(dir, "versions/0"), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, posterRoleFile), []byte(role), 0o644); err != nil {
			t.Fatal(err)
		}
		if id != "" {
			if err := os.WriteFile(filepath.Join(dir, posterDescIDFile), []byte(id), 0o644); err != nil {
				t.Fatal(err)
			}
		}
		return dir
	}
	broken := config(clockPosterID, "BROKEN", ambientPosterRole, "")
	kept := []string{
		config(clockPosterID, "GOOD", ambientPosterRole, "some.descriptor"),
		config(clockPosterID, "LOCKSCREEN", "PRPosterRoleLockScreen", ""),
		config("com.apple.other.Poster", "OTHER", ambientPosterRole, ""),
	}

	// Twice: a second run finds nothing left to do.
	for i := 0; i < 2; i++ {
		if err := quarantineBrokenPosters(root); err != nil {
			t.Fatal(err)
		}
	}

	if _, err := os.Stat(broken); !os.IsNotExist(err) {
		t.Errorf("broken configuration still in the store: %v", err)
	}
	if _, err := os.Stat(filepath.Join(root, brokenPostersDir, "BROKEN", posterRoleFile)); err != nil {
		t.Errorf("broken configuration not kept aside: %v", err)
	}
	for _, dir := range kept {
		if _, err := os.Stat(dir); err != nil {
			t.Errorf("%s was moved: %v", filepath.Base(dir), err)
		}
	}
}

func TestQuarantineKeepsEarlierBackupsAndGoesOn(t *testing.T) {
	root := t.TempDir()
	store := filepath.Join(root, "private/var/mobile/Library/Application Support",
		"PRBPosterExtensionDataStore")
	config := func(n, uuid string, descriptor bool) string {
		dir := filepath.Join(store, n, "Extensions", clockPosterID, "configurations", uuid)
		if err := os.MkdirAll(filepath.Join(dir, "versions/0"), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, posterRoleFile), []byte(ambientPosterRole), 0o644); err != nil {
			t.Fatal(err)
		}
		if descriptor { // a descriptor identifier that cannot be read: a directory
			if err := os.MkdirAll(filepath.Join(dir, posterDescIDFile), 0o755); err != nil {
				t.Fatal(err)
			}
		}
		return dir
	}

	// The same UUID in two stores, and once more after a restore: three copies to keep.
	config("60", "SAME", false)
	config("61", "SAME", false)
	if err := quarantineBrokenPosters(root); err != nil {
		t.Fatal(err)
	}
	config("61", "SAME", false)
	if err := quarantineBrokenPosters(root); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"SAME", "SAME.2", "SAME.3"} {
		if _, err := os.Stat(filepath.Join(root, brokenPostersDir, name, posterRoleFile)); err != nil {
			t.Errorf("backup %s missing: %v", name, err)
		}
	}

	// One that cannot be read does not keep the next one in the store, and is reported.
	bad := config("60", "A-UNREADABLE", true)
	broken := config("61", "B-BROKEN", false)
	err := quarantineBrokenPosters(root)
	if err == nil {
		t.Error("the unreadable configuration was not reported")
	}
	if _, statErr := os.Stat(broken); !os.IsNotExist(statErr) {
		t.Errorf("a configuration after the failing one was left in the store: %v", statErr)
	}
	if _, statErr := os.Stat(bad); statErr != nil {
		t.Errorf("the unreadable configuration was moved: %v", statErr)
	}
}

func TestQuarantineRejectsSymlinks(t *testing.T) {
	root := t.TempDir()
	outside := t.TempDir()

	// Symlinked configuration pointing outside the root must not be followed or moved.
	outsideCfg := filepath.Join(outside, "OUTSIDE-CFG")
	if err := os.MkdirAll(filepath.Join(outsideCfg, "versions/0"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(outsideCfg, posterRoleFile), []byte(ambientPosterRole), 0o644); err != nil {
		t.Fatal(err)
	}
	cfgDir := filepath.Join(root, "private/var/mobile/Library/Application Support",
		"PRBPosterExtensionDataStore/61/Extensions", clockPosterID, "configurations")
	if err := os.MkdirAll(cfgDir, 0o755); err != nil {
		t.Fatal(err)
	}
	cfgLink := filepath.Join(cfgDir, "SYMLINK-CFG")
	if err := os.Symlink(outsideCfg, cfgLink); err != nil {
		t.Fatal(err)
	}

	// Symlinked role or versions inside a real configuration must be skipped.
	symRole := filepath.Join(cfgDir, "SYMLINK-ROLE")
	if err := os.MkdirAll(filepath.Join(symRole, "versions/0"), 0o755); err != nil {
		t.Fatal(err)
	}
	outsideRole := filepath.Join(outside, "role")
	if err := os.WriteFile(outsideRole, []byte(ambientPosterRole), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideRole, filepath.Join(symRole, posterRoleFile)); err != nil {
		t.Fatal(err)
	}

	symVersions := filepath.Join(cfgDir, "SYMLINK-VERSIONS")
	if err := os.MkdirAll(symVersions, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(symVersions, posterRoleFile), []byte(ambientPosterRole), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(outsideCfg, "versions"), filepath.Join(symVersions, "versions")); err != nil {
		t.Fatal(err)
	}

	if err := quarantineBrokenPosters(root); err != nil {
		t.Fatalf("unexpected error skipping symlinked configurations: %v", err)
	}
	if _, err := os.Stat(filepath.Join(outsideCfg, posterRoleFile)); err != nil {
		t.Errorf("outside configuration was modified or moved: %v", err)
	}
	if _, err := os.Lstat(cfgLink); err != nil {
		t.Errorf("symlinked configuration entry was moved: %v", err)
	}
	for _, kept := range []string{symRole, symVersions} {
		if _, err := os.Lstat(kept); err != nil {
			t.Errorf("%s was moved: %v", filepath.Base(kept), err)
		}
	}

	// Symlinked descriptor identifier must skip without failing fwprep job and leave the poster in place.
	symDesc := filepath.Join(cfgDir, "SYMLINK-DESC")
	if err := os.MkdirAll(filepath.Join(symDesc, "versions/0"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(symDesc, posterRoleFile), []byte(ambientPosterRole), 0o644); err != nil {
		t.Fatal(err)
	}
	outsideEmpty := filepath.Join(outside, "empty")
	if err := os.WriteFile(outsideEmpty, nil, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideEmpty, filepath.Join(symDesc, posterDescIDFile)); err != nil {
		t.Fatal(err)
	}
	if err := quarantineBrokenPosters(root); err != nil {
		t.Errorf("unexpected error for symlinked descriptor identifier: %v", err)
	}
	if _, err := os.Lstat(symDesc); err != nil {
		t.Errorf("poster with symlinked descriptor identifier was moved: %v", err)
	}

	// Symlinked brokenPostersDir must refuse moving a broken configuration out of root.
	t.Run("symlinked brokenPostersDir", func(t *testing.T) {
		root := t.TempDir()
		outside := t.TempDir()
		cfgDir := filepath.Join(root, "private/var/mobile/Library/Application Support",
			"PRBPosterExtensionDataStore/61/Extensions", clockPosterID, "configurations")
		outsideDst := filepath.Join(outside, "quarantine")
		if err := os.Mkdir(outsideDst, 0o755); err != nil {
			t.Fatal(err)
		}
		brokenDstLink := filepath.Join(root, brokenPostersDir)
		if err := os.MkdirAll(filepath.Dir(brokenDstLink), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(outsideDst, brokenDstLink); err != nil {
			t.Fatal(err)
		}
		realBroken := filepath.Join(cfgDir, "REAL-BROKEN")
		if err := os.MkdirAll(filepath.Join(realBroken, "versions/0"), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(realBroken, posterRoleFile), []byte(ambientPosterRole), 0o644); err != nil {
			t.Fatal(err)
		}
		if err := quarantineBrokenPosters(root); err == nil {
			t.Error("expected error when brokenPostersDir is a symlink")
		}
		if _, err := os.Lstat(realBroken); err != nil {
			t.Errorf("broken poster was moved through symlinked brokenPostersDir: %v", err)
		}
		if _, err := os.Lstat(filepath.Join(outsideDst, "REAL-BROKEN")); !os.IsNotExist(err) {
			t.Errorf("broken poster escaped into outsideDst: %v", err)
		}
	})
}
