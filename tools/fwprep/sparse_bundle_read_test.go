// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func writeSparseTestInfo(t *testing.T, dir string) {
	t.Helper()
	if err := writePlist(filepath.Join(dir, "Info.plist"), map[string]any{
		"diskimage-bundle-type": "com.apple.diskimage.sparsebundle",
		"band-size":             1 << 20,
		"size":                  2 << 20,
	}); err != nil {
		t.Fatal(err)
	}
}

func TestSparseBundleReadAtNegativeOffset(t *testing.T) {
	dir := t.TempDir()
	writeSparseTestInfo(t, dir)
	b, err := openSparseBundle(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer b.Close()
	buf := make([]byte, 16)
	if n, err := b.ReadAt(buf, -1); err == nil || n != 0 {
		t.Fatalf("negative offset read returned %d, %v; want error", n, err)
	}
}

func TestSparseBundleHardening(t *testing.T) {
	t.Run("Info.plist symlinks rejected", func(t *testing.T) {
		outside := filepath.Join(t.TempDir(), "Info.plist")
		writeSparseTestInfo(t, filepath.Dir(outside))

		extDir := t.TempDir()
		if err := os.Symlink(outside, filepath.Join(extDir, "Info.plist")); err != nil {
			t.Fatal(err)
		}
		if _, err := openSparseBundle(extDir); err == nil {
			t.Fatal("accepted external Info.plist symlink")
		}

		relDir := t.TempDir()
		if err := writePlist(filepath.Join(relDir, "real-info.plist"), map[string]any{
			"diskimage-bundle-type": "com.apple.diskimage.sparsebundle",
			"band-size":             1 << 20,
			"size":                  2 << 20,
		}); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink("real-info.plist", filepath.Join(relDir, "Info.plist")); err != nil {
			t.Fatal(err)
		}
		if _, err := openSparseBundle(relDir); err == nil {
			t.Fatal("accepted relative in-root Info.plist symlink")
		}
	})

	t.Run("Info.plist fifo and size boundary", func(t *testing.T) {
		fifoDir := t.TempDir()
		if err := syscall.Mkfifo(filepath.Join(fifoDir, "Info.plist"), 0o600); err != nil {
			t.Fatalf("mkfifo: %v", err)
		}
		if _, err := openSparseBundle(fifoDir); err == nil {
			t.Fatal("accepted FIFO Info.plist")
		}

		sizeDir := t.TempDir()
		head := `<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>` +
			`<key>diskimage-bundle-type</key><string>com.apple.diskimage.sparsebundle</string>` +
			`<key>band-size</key><integer>4096</integer>` +
			`<key>size</key><integer>8192</integer>` +
			`</dict>`
		tail := `</plist>`
		padLen := maxSparseInfoBytes - len(head) - len(tail) - len("<!---->")
		if padLen < 0 {
			t.Fatalf("invalid padding length %d", padLen)
		}
		exact := make([]byte, 0, maxSparseInfoBytes)
		exact = append(exact, head...)
		exact = append(exact, "<!--"...)
		exact = append(exact, bytes.Repeat([]byte("a"), padLen)...)
		exact = append(exact, "-->"...)
		exact = append(exact, tail...)
		if err := os.WriteFile(filepath.Join(sizeDir, "Info.plist"), exact, 0o644); err != nil {
			t.Fatal(err)
		}
		b, err := openSparseBundle(sizeDir)
		if err != nil {
			t.Fatalf("exact Info.plist size rejected: %v", err)
		}
		b.Close()

		over := append(exact, '\n')
		if err := os.WriteFile(filepath.Join(sizeDir, "Info.plist"), over, 0o644); err != nil {
			t.Fatal(err)
		}
		if _, err := openSparseBundle(sizeDir); err == nil {
			t.Fatal("accepted oversized Info.plist")
		}
	})

	t.Run("token symlinks rejected", func(t *testing.T) {
		outside := filepath.Join(t.TempDir(), "empty-token")
		if err := os.WriteFile(outside, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		for _, tc := range []struct {
			name   string
			target string
			seed   bool
		}{
			{"external", outside, false},
			{"relative", "real-token", true},
			{"dangling", "missing-token", false},
		} {
			t.Run(tc.name, func(t *testing.T) {
				dir := t.TempDir()
				writeSparseTestInfo(t, dir)
				if tc.seed {
					if err := os.WriteFile(filepath.Join(dir, tc.target), nil, 0o600); err != nil {
						t.Fatal(err)
					}
				}
				if err := os.Symlink(tc.target, filepath.Join(dir, "token")); err != nil {
					t.Fatal(err)
				}
				if _, err := openSparseBundle(dir); err == nil {
					t.Fatalf("accepted %s token symlink", tc.name)
				}
			})
		}
	})

	t.Run("bands directory symlinks rejected at open and after swap", func(t *testing.T) {
		outside := t.TempDir()
		if err := os.WriteFile(filepath.Join(outside, "0"), []byte("secret"), 0o600); err != nil {
			t.Fatal(err)
		}
		for _, tc := range []struct {
			name   string
			target string
			seed   bool
		}{
			{"external", outside, false},
			{"relative", "real-bands", true},
		} {
			t.Run(tc.name, func(t *testing.T) {
				dir := t.TempDir()
				writeSparseTestInfo(t, dir)
				if tc.seed {
					if err := os.Mkdir(filepath.Join(dir, tc.target), 0o755); err != nil {
						t.Fatal(err)
					}
				}
				if err := os.Symlink(tc.target, filepath.Join(dir, "bands")); err != nil {
					t.Fatal(err)
				}
				if _, err := openSparseBundle(dir); err == nil {
					t.Fatalf("accepted %s bands symlink at open", tc.name)
				}
			})
		}

		swapDir := t.TempDir()
		writeSparseTestInfo(t, swapDir)
		b, err := openSparseBundle(swapDir)
		if err != nil {
			t.Fatal(err)
		}
		defer b.Close()
		if err := os.Symlink(outside, filepath.Join(swapDir, "bands")); err != nil {
			t.Fatal(err)
		}
		buf := make([]byte, 6)
		if _, err := b.ReadAt(buf, 0); err == nil {
			t.Fatal("accepted bands directory symlink swapped in after open")
		}
		if bytes.Equal(buf, []byte("secret")) {
			t.Fatal("read leaked bytes from outside swapped bands symlink")
		}
	})

	t.Run("band file symlinks rejected", func(t *testing.T) {
		outside := filepath.Join(t.TempDir(), "outside-band")
		if err := os.WriteFile(outside, []byte("secret"), 0o600); err != nil {
			t.Fatal(err)
		}
		for _, tc := range []struct {
			name   string
			target string
			seed   bool
		}{
			{"external", outside, false},
			{"relative", "real-0", true},
		} {
			t.Run(tc.name, func(t *testing.T) {
				dir := t.TempDir()
				writeSparseTestInfo(t, dir)
				bands := filepath.Join(dir, "bands")
				if err := os.Mkdir(bands, 0o755); err != nil {
					t.Fatal(err)
				}
				if tc.seed {
					if err := os.WriteFile(filepath.Join(bands, tc.target), []byte("secret"), 0o600); err != nil {
						t.Fatal(err)
					}
				}
				if err := os.Symlink(tc.target, filepath.Join(bands, "0")); err != nil {
					t.Fatal(err)
				}
				b, err := openSparseBundle(dir)
				if err != nil {
					t.Fatal(err)
				}
				defer b.Close()
				buf := make([]byte, 6)
				if _, err := b.ReadAt(buf, 0); err == nil {
					t.Fatalf("accepted %s band symlink", tc.name)
				}
				if bytes.Equal(buf, []byte("secret")) {
					t.Fatalf("read leaked bytes from %s band symlink", tc.name)
				}
			})
		}
	})

	t.Run("fifo and directory band rejected without blocking", func(t *testing.T) {
		for _, kind := range []string{"fifo", "dir"} {
			t.Run(kind, func(t *testing.T) {
				dir := t.TempDir()
				writeSparseTestInfo(t, dir)
				bands := filepath.Join(dir, "bands")
				if err := os.Mkdir(bands, 0o755); err != nil {
					t.Fatal(err)
				}
				band0 := filepath.Join(bands, "0")
				if kind == "fifo" {
					if err := syscall.Mkfifo(band0, 0o600); err != nil {
						t.Fatalf("mkfifo: %v", err)
					}
				} else {
					if err := os.Mkdir(band0, 0o755); err != nil {
						t.Fatal(err)
					}
				}
				b, err := openSparseBundle(dir)
				if err != nil {
					t.Fatal(err)
				}
				defer b.Close()
				if _, err := b.ReadAt(make([]byte, 16), 0); err == nil {
					t.Fatalf("accepted %s band", kind)
				}
			})
		}
	})

	t.Run("double close and read after close", func(t *testing.T) {
		dir := t.TempDir()
		writeSparseTestInfo(t, dir)
		b, err := openSparseBundle(dir)
		if err != nil {
			t.Fatal(err)
		}
		b.Close()
		b.Close()
		if _, err := b.ReadAt(make([]byte, 16), 0); !errors.Is(err, fs.ErrClosed) {
			t.Fatalf("ReadAt after Close error = %v, want fs.ErrClosed", err)
		}
	})
}
