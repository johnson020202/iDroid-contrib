// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"os"
	"path/filepath"
	"syscall"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestSeedAirPlayClock(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "private/var/mobile/Library/Preferences/com.apple.airplay.plist")

	// No preferences yet: the key is made.
	if err := seedAirPlayClock(root); err != nil {
		t.Fatal(err)
	}
	if v := readDict(t, path)[airplayClockKey]; v != uint64(1) {
		t.Fatalf("%s = %#v, want 1", airplayClockKey, v)
	}

	// Other preferences stay, and so does a value the user set.
	if err := writePlist(path, map[string]any{"alternateSenderListenerEnable": 1, airplayClockKey: 0}); err != nil {
		t.Fatal(err)
	}
	if err := seedAirPlayClock(root); err != nil {
		t.Fatal(err)
	}
	prefs := readDict(t, path)
	if prefs[airplayClockKey] != uint64(0) || prefs["alternateSenderListenerEnable"] != uint64(1) {
		t.Fatalf("preferences changed: %#v", prefs)
	}

	// Without the key, it is added beside the others.
	if err := writePlist(path, map[string]any{"alternateSenderListenerEnable": 1}); err != nil {
		t.Fatal(err)
	}
	if err := seedAirPlayClock(root); err != nil {
		t.Fatal(err)
	}
	prefs = readDict(t, path)
	if prefs[airplayClockKey] != uint64(1) || prefs["alternateSenderListenerEnable"] != uint64(1) {
		t.Fatalf("preferences: %#v", prefs)
	}

	// A file that is not a dictionary is left as it is.
	if err := os.WriteFile(path, []byte("not a plist"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := seedAirPlayClock(root); err == nil {
		t.Fatal("a damaged file was rewritten")
	}
}

func TestSeedAirPlayClockHardening(t *testing.T) {
	t.Run("external leaf symlink", func(t *testing.T) {
		for _, tc := range []struct {
			name string
			doc  map[string]any
		}{
			{"with key", map[string]any{airplayClockKey: 1}},
			{"without key", map[string]any{"alternateSenderListenerEnable": 1}},
		} {
			t.Run(tc.name, func(t *testing.T) {
				root := t.TempDir()
				outside := filepath.Join(t.TempDir(), "outside.plist")
				if err := writePlist(outside, tc.doc); err != nil {
					t.Fatal(err)
				}
				orig, err := os.ReadFile(outside)
				if err != nil {
					t.Fatal(err)
				}
				dst := filepath.Join(root, airplayPrefsRelPath)
				if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
					t.Fatal(err)
				}
				if err := os.Symlink(outside, dst); err != nil {
					t.Fatal(err)
				}
				if err := seedAirPlayClock(root); err == nil {
					t.Fatal("expected external leaf symlink to be refused")
				}
				after, err := os.ReadFile(outside)
				if err != nil || !bytes.Equal(after, orig) {
					t.Fatalf("outside plist modified: err=%v", err)
				}
			})
		}
	})

	t.Run("relative in-root leaf symlink", func(t *testing.T) {
		root := t.TempDir()
		dst := filepath.Join(root, airplayPrefsRelPath)
		if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
			t.Fatal(err)
		}
		target := filepath.Join(filepath.Dir(dst), "real.plist")
		if err := writePlist(target, map[string]any{airplayClockKey: 1}); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink("real.plist", dst); err != nil {
			t.Fatal(err)
		}
		if err := seedAirPlayClock(root); err == nil {
			t.Fatal("expected relative in-root leaf symlink to be refused")
		}
	})

	t.Run("external parent symlink", func(t *testing.T) {
		root := t.TempDir()
		outside := t.TempDir()
		prefsDir := filepath.Join(root, airplayPrefsRelPath)
		parent := filepath.Dir(filepath.Dir(prefsDir))
		if err := os.MkdirAll(parent, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(outside, filepath.Dir(prefsDir)); err != nil {
			t.Fatal(err)
		}
		if err := seedAirPlayClock(root); err == nil {
			t.Fatal("expected external parent symlink to be refused")
		}
		if entries, err := os.ReadDir(outside); err != nil || len(entries) != 0 {
			t.Fatalf("files created outside root: entries=%v err=%v", entries, err)
		}
	})

	t.Run("relative in-root parent symlink", func(t *testing.T) {
		root := t.TempDir()
		prefsDir := filepath.Dir(filepath.Join(root, airplayPrefsRelPath))
		parent := filepath.Dir(prefsDir)
		other := filepath.Join(parent, "OtherPrefs")
		if err := os.MkdirAll(other, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink("OtherPrefs", prefsDir); err != nil {
			t.Fatal(err)
		}
		if err := seedAirPlayClock(root); err == nil {
			t.Fatal("expected relative in-root parent symlink to be refused")
		}
		if entries, err := os.ReadDir(other); err != nil || len(entries) != 0 {
			t.Fatalf("files created through symlinked parent: entries=%v err=%v", entries, err)
		}
	})

	t.Run("fifo rejected without blocking", func(t *testing.T) {
		root := t.TempDir()
		dst := filepath.Join(root, airplayPrefsRelPath)
		if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := syscall.Mkfifo(dst, 0o600); err != nil {
			t.Fatalf("mkfifo: %v", err)
		}
		if err := seedAirPlayClock(root); err == nil {
			t.Fatal("expected FIFO to be refused")
		}
	})

	t.Run("size boundary", func(t *testing.T) {
		root := t.TempDir()
		dst := filepath.Join(root, airplayPrefsRelPath)
		if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
			t.Fatal(err)
		}
		head := `<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>keep</key><integer>1</integer></dict>`
		tail := `</plist>`
		padLen := airplayPrefsMaxBytes - len(head) - len(tail) - len("<!---->")
		if padLen < 0 {
			t.Fatalf("invalid padding length %d", padLen)
		}
		exact := make([]byte, 0, airplayPrefsMaxBytes)
		exact = append(exact, head...)
		exact = append(exact, "<!--"...)
		exact = append(exact, bytes.Repeat([]byte("a"), padLen)...)
		exact = append(exact, "-->"...)
		exact = append(exact, tail...)
		if len(exact) != airplayPrefsMaxBytes {
			t.Fatalf("exact len = %d, want %d", len(exact), airplayPrefsMaxBytes)
		}
		var check map[string]any
		if _, err := plist.Unmarshal(exact, &check); err != nil {
			t.Fatalf("fixture is not a valid plist: %v", err)
		}
		if err := os.WriteFile(dst, exact, 0o644); err != nil {
			t.Fatal(err)
		}
		if err := seedAirPlayClock(root); err != nil {
			t.Fatalf("exact boundary plist rejected: %v", err)
		}
		prefs := readDict(t, dst)
		if prefs[airplayClockKey] != uint64(1) || prefs["keep"] != uint64(1) {
			t.Fatalf("unexpected plist contents: %#v", prefs)
		}

		over := append(exact, '\n')
		if err := os.WriteFile(dst, over, 0o644); err != nil {
			t.Fatal(err)
		}
		if err := seedAirPlayClock(root); err == nil {
			t.Fatal("expected oversized plist to be refused")
		}
		fi, err := os.Lstat(dst)
		if err != nil || fi.Size() != int64(len(over)) {
			t.Fatalf("oversized plist modified: fi=%v err=%v", fi, err)
		}
	})

	t.Run("preserves existing mode under umask 0077", func(t *testing.T) {
		old := syscall.Umask(0o077)
		defer syscall.Umask(old)

		root := t.TempDir()
		dst := filepath.Join(root, airplayPrefsRelPath)
		if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := writePlist(dst, map[string]any{"alternateSenderListenerEnable": 1}); err != nil {
			t.Fatal(err)
		}
		if err := os.Chmod(dst, 0o640); err != nil {
			t.Fatal(err)
		}
		if err := seedAirPlayClock(root); err != nil {
			t.Fatalf("seedAirPlayClock failed: %v", err)
		}
		fi, err := os.Lstat(dst)
		if err != nil {
			t.Fatal(err)
		}
		if got := fi.Mode().Perm(); got != 0o640 {
			t.Fatalf("mode = %#o, want 0640", got)
		}
	})
}
