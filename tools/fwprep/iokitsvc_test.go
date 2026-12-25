// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"syscall"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestSyncPackageServices(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "private/var/jb/Library/idroid/IOKitServices")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	out := filepath.Join(root, packageServicesPath)
	put := func(name string, manifest map[string]any) {
		t.Helper()
		if err := writePlist(filepath.Join(dir, name), manifest); err != nil {
			t.Fatal(err)
		}
	}
	// No manifest: no file.
	if _, err := syncPackageServices(root, true); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(out); !os.IsNotExist(err) {
		t.Fatal("a file without manifests", err)
	}

	put("a-example.plist", map[string]any{
		"IOClass": "org_example_Driver", "Socket": "/var/jb/var/run/example.sock",
		"Properties": map[string]any{"Version": uint64(2), "Name": "example", "On": true,
			"Blob": []byte{1, 2}, "List": []any{"x", uint64(1)}, "Sub": map[string]any{"b": "2", "a": "1"}},
	})
	// As a package's file may be: the old text form, with its own client class.
	text := `{ IOClass = "org.example.Other"; IOUserClientClass = OtherClient; Socket = "/var/jb/tmp/other.sock"; }`
	if err := os.WriteFile(filepath.Join(dir, "b-other.plist"), []byte(text), 0o644); err != nil {
		t.Fatal(err)
	}
	// What is no service: no class, a name that is none, a socket outside the packages'
	// tree or not a plain path, an identity set among the properties, a second manifest for
	// a class, a value the registry has no kind for, and files that are no manifests.
	put("c-noclass.plist", map[string]any{"Socket": "/var/jb/tmp/x.sock"})
	put("c-badclass.plist", map[string]any{"IOClass": "has space", "Socket": "/var/jb/tmp/x.sock"})
	put("c-outside.plist", map[string]any{"IOClass": "Outside", "Socket": "/var/run/x.sock"})
	put("c-dots.plist", map[string]any{"IOClass": "Dots", "Socket": "/var/jb/../run/x.sock"})
	put("c-nosocket.plist", map[string]any{"IOClass": "NoSocket"})
	put("c-identity.plist", map[string]any{"IOClass": "Identity", "Socket": "/var/jb/tmp/x.sock",
		"Properties": map[string]any{"IOProviderClass": "AppleARMPE"}})
	put("c-second.plist", map[string]any{"IOClass": "org_example_Driver", "Socket": "/var/jb/tmp/second.sock"})
	put("c-float.plist", map[string]any{"IOClass": "Float", "Socket": "/var/jb/tmp/x.sock",
		"Properties": map[string]any{"Ratio": 1.5}})
	if err := os.WriteFile(filepath.Join(dir, "c-broken.plist"), []byte("{ IOClass = "), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "README"), []byte("no manifest"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(dir, "a-example.plist"), filepath.Join(dir, "c-link.plist")); err != nil {
		t.Fatal(err)
	}

	want := serializeRegistry(vDict{{"services", vArray{
		vDict{{"class", vStr("org_example_Driver")}, {"socket", vStr("/var/jb/var/run/example.sock")},
			{"props", vDict{{"IOClass", vStr("org_example_Driver")}, {"IOProviderClass", vStr("IOResources")},
				{"IOMatchCategory", vStr("org_example_Driver")}, {"IOUserClientClass", vStr("org_example_DriverUserClient")},
				{"Blob", vData{1, 2}}, {"List", vArray{vStr("x"), vNum(1)}}, {"Name", vStr("example")}, {"On", vBool(true)},
				{"Sub", vDict{{"a", vStr("1")}, {"b", vStr("2")}}}, {"Version", vNum(2)}}}},
		vDict{{"class", vStr("org.example.Other")}, {"socket", vStr("/var/jb/tmp/other.sock")},
			{"props", vDict{{"IOClass", vStr("org.example.Other")}, {"IOProviderClass", vStr("IOResources")},
				{"IOMatchCategory", vStr("org.example.Other")}, {"IOUserClientClass", vStr("OtherClient")}}}},
	}}})
	if _, err := syncPackageServices(root, true); err != nil {
		t.Fatal(err)
	}
	have, err := os.ReadFile(out)
	if err != nil || !bytes.Equal(have, want) {
		t.Fatalf("services file: %v\n have %q\n want %q", err, have, want)
	}

	// Nothing new, nothing written.
	st, _ := os.Stat(out)
	if err := os.Chtimes(out, st.ModTime().Add(-3600e9), st.ModTime().Add(-3600e9)); err != nil {
		t.Fatal(err)
	}
	before, _ := os.Stat(out)
	if _, err := syncPackageServices(root, true); err != nil {
		t.Fatal(err)
	}
	if after, _ := os.Stat(out); !after.ModTime().Equal(before.ModTime()) {
		t.Error("the file was written again")
	}

	// The setting off: no file, and none to remove the next time; the manifests stay.
	for range 2 {
		if _, err := syncPackageServices(root, false); err != nil {
			t.Fatal(err)
		}
		if _, err := os.Stat(out); !os.IsNotExist(err) {
			t.Fatal("a file with packages off", err)
		}
	}
	if _, err := os.Stat(filepath.Join(dir, "a-example.plist")); err != nil {
		t.Error(err)
	}
}

// A service brings back the firmware's jobs that are disabled for want of it, and only
// those; without packages they are disabled again.
func TestPackageServiceRestoresJobs(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	manifests := filepath.Join(root, "private/var/jb/Library/idroid/IOKitServices")
	db := filepath.Join(root, "private/var/db/com.apple.xpc.launchd")
	for _, d := range []string{xpc, manifests} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	const (
		wanted   = "com.apple.fairplayd.H2" // disabled by fwprep, and named by the manifest
		unwanted = "com.apple.lskdd"        // disabled by fwprep, named by no manifest
		lsdKey   = "/System/Library/LaunchDaemons/com.apple.lsd.plist"
		fpKey    = "/System/Library/LaunchDaemons/com.apple.fairplayd.H2.plist"
		lskdKey  = "/System/Library/LaunchDaemons/com.apple.lskdd.plist"
	)
	firmware := map[string]any{"LaunchDaemons": map[string]any{
		lsdKey: map[string]any{"Label": "com.apple.lsd", "Program": "/usr/libexec/lsd"},
		fpKey: map[string]any{"Label": wanted, "Program": "/usr/sbin/fairplayd.H2", "RunAtLoad": true,
			"KeepAlive": true, "MachServices": map[string]any{"com.apple.fairplayd.versioned": true}},
		lskdKey: map[string]any{"Label": unwanted, "Program": "/usr/libexec/lskdd"},
	}}
	cache := filepath.Join(xpc, "launchd.plist")
	if err := writePlist(cache, firmware); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(manifests, "fp.plist"), map[string]any{
		"IOClass": "org_example_Driver", "Socket": "/var/jb/tmp/x.sock",
		"LaunchDaemons": []any{wanted, "com.apple.lsd", "org.example.none"}}); err != nil {
		t.Fatal(err)
	}
	jobs := func() map[string]any {
		t.Helper()
		raw, err := os.ReadFile(cache)
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		return doc["LaunchDaemons"].(map[string]any)
	}
	overrides := func() map[string]any {
		t.Helper()
		raw, err := os.ReadFile(filepath.Join(db, "disabled.plist"))
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		return doc
	}

	// The first run keeps the firmware's cache as .orig and prunes it; the service's job is
	// back in it, to be started by its Mach service, and no longer overridden as disabled.
	for range 2 {
		if err := jobCmd([]string{"-root", root, "-packages"}); err != nil {
			t.Fatal(err)
		}
		lds := jobs()
		want := map[string]any{"Label": wanted, "Program": "/usr/sbin/fairplayd.H2",
			"MachServices": map[string]any{"com.apple.fairplayd.versioned": true}}
		if !reflect.DeepEqual(lds[fpKey], want) {
			t.Fatalf("the job brought back = %#v", lds[fpKey])
		}
		if _, there := lds[lskdKey]; there {
			t.Error("a disabled job no manifest names is in the cache")
		}
		if _, there := lds[lsdKey]; !there {
			t.Error("the system's job is gone")
		}
		o := overrides()
		if _, disabled := o[wanted]; disabled {
			t.Errorf("%s is still overridden as disabled", wanted)
		}
		if o[unwanted] != true {
			t.Errorf("%s is not disabled", unwanted)
		}
		if _, touched := o["com.apple.lsd"]; touched {
			t.Error("a job fwprep does not disable was overridden")
		}
	}

	// Without packages: disabled again, both ways.
	for range 2 {
		if err := jobCmd([]string{"-root", root}); err != nil {
			t.Fatal(err)
		}
		if _, there := jobs()[fpKey]; there {
			t.Fatal("the job is still in the cache with packages off")
		}
		if overrides()[wanted] != true {
			t.Fatalf("%s is not disabled with packages off", wanted)
		}
	}
}

func TestPackageServicesConfineRootAndSkipFIFOs(t *testing.T) {
	outside := t.TempDir()
	outsideManifest := filepath.Join(outside, "escape.plist")
	if err := writePlist(outsideManifest, map[string]any{
		"IOClass": "org_example_Escape",
		"Socket":  "/var/jb/tmp/escape.sock",
	}); err != nil {
		t.Fatal(err)
	}

	root := t.TempDir()
	manifests := filepath.Join(root, "private/var/jb/Library/idroid/IOKitServices")
	if err := os.MkdirAll(manifests, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideManifest, filepath.Join(manifests, "sym.plist")); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Mkfifo(filepath.Join(manifests, "fifo.plist"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(manifests, "huge.plist"), map[string]any{
		"IOClass": "org_example_Huge",
		"Socket":  "/var/jb/tmp/huge.sock",
		"Properties": map[string]any{
			"Blob": strings.Repeat("a", packageServiceMaxSize+1),
		},
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := syncPackageServices(root, true); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(root, packageServicesPath)); !os.IsNotExist(err) {
		t.Fatalf("unexpected package-services.bin created: %v", err)
	}

	// Symlinked IOKitServices directory must not pull manifests from outside root.
	symDirRoot := t.TempDir()
	idroidDir := filepath.Join(symDirRoot, "private/var/jb/Library/idroid")
	if err := os.MkdirAll(idroidDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(idroidDir, "IOKitServices")); err != nil {
		t.Fatal(err)
	}
	if _, err := syncPackageServices(symDirRoot, true); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(symDirRoot, packageServicesPath)); !os.IsNotExist(err) {
		t.Fatalf("symlinked IOKitServices escaped root: %v", err)
	}

	// Symlinked package-services.bin or parent directory must fail without touching outside.
	outsideBin := filepath.Join(outside, "package-services.bin")
	if err := os.WriteFile(outsideBin, []byte("keep"), 0o644); err != nil {
		t.Fatal(err)
	}
	binPath := filepath.Join(root, packageServicesPath)
	if err := os.MkdirAll(filepath.Dir(binPath), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideBin, binPath); err != nil {
		t.Fatal(err)
	}
	if _, err := syncPackageServices(root, false); err == nil {
		t.Fatal("symlinked package-services.bin was accepted")
	}
	if got, err := os.ReadFile(outsideBin); err != nil || string(got) != "keep" {
		t.Fatalf("outside package-services.bin modified: %q, %v", got, err)
	}
	symCacheRoot := t.TempDir()
	cachesDir := filepath.Join(symCacheRoot, "System/Library/Caches")
	if err := os.MkdirAll(cachesDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(cachesDir, "idroid")); err != nil {
		t.Fatal(err)
	}
	if _, err := syncPackageServices(symCacheRoot, false); err == nil {
		t.Fatal("symlinked System/Library/Caches/idroid was accepted")
	}

	// Oversized regular package-services.bin must be removed (disabled) or replaced (enabled).
	bigRoot := t.TempDir()
	bigBin := filepath.Join(bigRoot, packageServicesPath)
	bigManifests := filepath.Join(bigRoot, "private/var/jb/Library/idroid/IOKitServices")
	for _, d := range []string{filepath.Dir(bigBin), bigManifests} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(bigBin, bytes.Repeat([]byte("x"), packageServicesCacheMaxSize+1), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := syncPackageServices(bigRoot, false); err != nil {
		t.Fatalf("disable sync with oversized package-services.bin failed: %v", err)
	}
	if _, err := os.Stat(bigBin); !os.IsNotExist(err) {
		t.Fatalf("oversized package-services.bin was not removed: %v", err)
	}
	if err := os.WriteFile(bigBin, bytes.Repeat([]byte("x"), packageServicesCacheMaxSize+1), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(bigManifests, "ok.plist"), map[string]any{
		"IOClass": "org_example_Ok",
		"Socket":  "/var/jb/tmp/ok.sock",
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := syncPackageServices(bigRoot, true); err != nil {
		t.Fatalf("enable sync with oversized package-services.bin failed: %v", err)
	}
	if st, err := os.Stat(bigBin); err != nil || st.Size() >= packageServicesCacheMaxSize {
		t.Fatalf("oversized package-services.bin not replaced: %v, %v", st, err)
	}

	// syncRestoredJobs must refuse symlinked/FIFO launchd.plist and symlinked launchd.plist.orig.
	badLaunchdRoot := t.TempDir()
	xpc := filepath.Join(badLaunchdRoot, "System/Library/xpc")
	if err := os.MkdirAll(xpc, 0o755); err != nil {
		t.Fatal(err)
	}
	launchdPath := filepath.Join(xpc, "launchd.plist")
	if err := os.Symlink(outsideManifest, launchdPath); err != nil {
		t.Fatal(err)
	}
	if err := syncRestoredJobs(badLaunchdRoot, map[string]bool{"com.apple.fairplayd.H2": true}); err == nil {
		t.Fatal("symlinked launchd.plist was accepted")
	}
	if err := os.Remove(launchdPath); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Mkfifo(launchdPath, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := syncRestoredJobs(badLaunchdRoot, map[string]bool{"com.apple.fairplayd.H2": true}); err == nil {
		t.Fatal("FIFO launchd.plist was accepted")
	}
	if err := os.Remove(launchdPath); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(launchdPath, map[string]any{"LaunchDaemons": map[string]any{}}); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideManifest, launchdPath+".orig"); err != nil {
		t.Fatal(err)
	}
	if err := syncRestoredJobs(badLaunchdRoot, map[string]bool{"com.apple.fairplayd.H2": true}); err == nil {
		t.Fatal("symlinked launchd.plist.orig was accepted")
	}

	// Identical generated cache larger than packageServicesCacheMaxSize must not be rewritten.
	largeRoot := t.TempDir()
	largeWant := bytes.Repeat([]byte("w"), packageServicesCacheMaxSize+16)
	if err := writePackageServices(largeRoot, largeWant); err != nil {
		t.Fatalf("initial large writePackageServices failed: %v", err)
	}
	largeBin := filepath.Join(largeRoot, packageServicesPath)
	beforeInfo, err := os.Stat(largeBin)
	if err != nil {
		t.Fatal(err)
	}
	if err := writePackageServices(largeRoot, largeWant); err != nil {
		t.Fatalf("second large writePackageServices failed: %v", err)
	}
	afterInfo, err := os.Stat(largeBin)
	if err != nil {
		t.Fatal(err)
	}
	if !os.SameFile(beforeInfo, afterInfo) {
		t.Fatal("identical large package-services.bin was unnecessarily rewritten")
	}

	// syncRestoredJobs must refresh .launchd.sha256 whenever it updates launchd.plist.
	sumRoot := t.TempDir()
	sumXpc := filepath.Join(sumRoot, "System/Library/xpc")
	if err := os.MkdirAll(sumXpc, 0o755); err != nil {
		t.Fatal(err)
	}
	const restoredLabel = "com.apple.fairplayd.H2"
	sumLaunchd := filepath.Join(sumXpc, "launchd.plist")
	if err := writePlist(sumLaunchd, map[string]any{"LaunchDaemons": map[string]any{}}); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(sumLaunchd+".orig", map[string]any{
		"LaunchDaemons": map[string]any{
			restoredLabel: map[string]any{"Label": restoredLabel, "RunAtLoad": true},
		},
	}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(sumXpc, launchdCacheSumFile), []byte("stale\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := syncRestoredJobs(sumRoot, map[string]bool{restoredLabel: true}); err != nil {
		t.Fatalf("syncRestoredJobs failed: %v", err)
	}
	updatedRaw, err := os.ReadFile(sumLaunchd)
	if err != nil {
		t.Fatal(err)
	}
	gotSum, err := os.ReadFile(filepath.Join(sumXpc, launchdCacheSumFile))
	if err != nil {
		t.Fatal(err)
	}
	if string(gotSum) != launchdChecksum(updatedRaw) {
		t.Fatalf("stale %s after syncRestoredJobs: got %q, want %q", launchdCacheSumFile, gotSum, launchdChecksum(updatedRaw))
	}
}
