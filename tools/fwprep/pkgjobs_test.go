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

func TestSyncPackageJobs(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	jobs := filepath.Join(root, "private/var/jb/Library/LaunchDaemons")
	for _, d := range []string{xpc, jobs} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	cache := filepath.Join(xpc, "launchd.plist")
	const lsdKey = "/System/Library/LaunchDaemons/com.apple.lsd.plist"
	firmware := map[string]any{"Label": "com.apple.lsd", "Program": "/usr/libexec/lsd",
		"MachServices": map[string]any{"com.apple.lsd.open": true}}
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{lsdKey: firmware}}); err != nil {
		t.Fatal(err)
	}
	read := func() map[string]any {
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
	put := func(name string, job map[string]any) {
		t.Helper()
		if err := writePlist(filepath.Join(jobs, name), job); err != nil {
			t.Fatal(err)
		}
	}

	good := map[string]any{"Label": "org.example.daemon",
		"ProgramArguments": []any{"/var/jb/usr/libexec/exampled", "serve"},
		"MachServices":     map[string]any{"org.example.daemon.xpc": true}, "RunAtLoad": true}
	put("org.example.daemon.plist", good)
	// As a package's file may be: XML, by hand.
	xml := `<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>
<key>Label</key><string>org.example.xml</string><key>Program</key><string>/var/jb/usr/bin/xmld</string>
</dict></plist>`
	if err := os.WriteFile(filepath.Join(jobs, "org.example.xml.plist"), []byte(xml), 0o644); err != nil {
		t.Fatal(err)
	}
	// What a package may not do: be a job of the system's, take a service one has, or
	// be no job at all.
	put("takes-label.plist", map[string]any{"Label": "com.apple.lsd", "Program": "/var/jb/usr/bin/x"})
	put("takes-service.plist", map[string]any{"Label": "org.example.thief", "Program": "/var/jb/usr/bin/x",
		"MachServices": map[string]any{"com.apple.lsd.open": true}})
	put("same-label.plist", map[string]any{"Label": "org.example.daemon", "Program": "/var/jb/usr/bin/x"})
	put("us.diatr.shshd.plist", map[string]any{"Label": "us.diatr.shshd", "Program": "/var/jb/bin/sh"})
	put("no-label.plist", map[string]any{"Program": "/var/jb/usr/bin/x"})
	put("no-program.plist", map[string]any{"Label": "org.example.none"})
	put("relative.plist", map[string]any{"Label": "org.example.relative", "ProgramArguments": []any{"x"}})
	put("disabled.plist", map[string]any{"Label": "org.example.off", "Program": "/var/jb/usr/bin/x", "Disabled": true})
	if err := os.WriteFile(filepath.Join(jobs, "broken.plist"), []byte("not a plist"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(jobs, "README"), []byte("not a job"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(lsdKey, filepath.Join(jobs, "link.plist")); err != nil {
		t.Fatal(err)
	}

	if err := syncPackageJobs(root, true); err != nil {
		t.Fatal(err)
	}
	lds := read()
	if len(lds) != 3 {
		t.Errorf("jobs = %v", reflect.ValueOf(lds).MapKeys())
	}
	if !reflect.DeepEqual(lds[packageJobKey+"org.example.daemon.plist"], good) {
		t.Errorf("package job = %#v", lds[packageJobKey+"org.example.daemon.plist"])
	}
	if job, _ := lds[packageJobKey+"org.example.xml.plist"].(map[string]any); job["Label"] != "org.example.xml" {
		t.Errorf("XML job = %#v", job)
	}
	if !reflect.DeepEqual(lds[lsdKey], firmware) {
		t.Errorf("firmware job changed: %#v", lds[lsdKey])
	}

	// Nothing new, nothing written.
	st, _ := os.Stat(cache)
	if err := os.Chtimes(cache, st.ModTime().Add(-3600e9), st.ModTime().Add(-3600e9)); err != nil {
		t.Fatal(err)
	}
	before, _ := os.Stat(cache)
	if err := syncPackageJobs(root, true); err != nil {
		t.Fatal(err)
	}
	if after, _ := os.Stat(cache); !after.ModTime().Equal(before.ModTime()) {
		t.Error("the cache was written again")
	}

	// A removed package's job goes, a changed one is taken again.
	if err := os.Remove(filepath.Join(jobs, "org.example.xml.plist")); err != nil {
		t.Fatal(err)
	}
	good["RunAtLoad"] = false
	put("org.example.daemon.plist", good)
	if err := syncPackageJobs(root, true); err != nil {
		t.Fatal(err)
	}
	lds = read()
	if len(lds) != 2 || !reflect.DeepEqual(lds[packageJobKey+"org.example.daemon.plist"], good) {
		t.Errorf("after a change: %#v", lds)
	}

	// The setting off: the system's jobs only, the packages' files where they were.
	if err := syncPackageJobs(root, false); err != nil {
		t.Fatal(err)
	}
	lds = read()
	if len(lds) != 1 || !reflect.DeepEqual(lds[lsdKey], firmware) {
		t.Errorf("with packages off: %#v", lds)
	}
	if _, err := os.Stat(filepath.Join(jobs, "org.example.daemon.plist")); err != nil {
		t.Error(err)
	}
}

// A job's file may have any name: one with other than ASCII characters is stored
// differently in the cache, and is taken out all the same.
func TestSyncPackageJobsNonASCIIName(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	jobs := filepath.Join(root, "private/var/jb/Library/LaunchDaemons")
	for _, d := range []string{xpc, jobs} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	cache := filepath.Join(xpc, "launchd.plist")
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{
		"/System/Library/LaunchDaemons/com.apple.lsd.plist": map[string]any{"Label": "com.apple.lsd", "Program": "/usr/libexec/lsd"}}}); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(jobs, "café.plist"),
		map[string]any{"Label": "org.example.cafe", "Program": "/var/jb/usr/libexec/cafed"}); err != nil {
		t.Fatal(err)
	}
	count := func() int {
		t.Helper()
		raw, err := os.ReadFile(cache)
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			t.Fatal(err)
		}
		return len(doc["LaunchDaemons"].(map[string]any))
	}
	if err := syncPackageJobs(root, true); err != nil {
		t.Fatal(err)
	}
	if count() != 2 {
		t.Fatalf("%d jobs with the package's", count())
	}
	if err := syncPackageJobs(root, false); err != nil {
		t.Fatal(err)
	}
	if count() != 1 {
		t.Fatalf("%d jobs with packages off", count())
	}
}

func TestSyncPackageJobsNoCache(t *testing.T) {
	if err := syncPackageJobs(t.TempDir(), true); err != nil {
		t.Fatal(err)
	}
}

// A boot that is to have no package daemon (a safe boot) has none even when another step
// of the preparation fails: here a staged system app that is broken.
func TestJobRemovesPackageJobsDespiteOtherFailures(t *testing.T) {
	root := t.TempDir()
	xpc := filepath.Join(root, "System/Library/xpc")
	for _, d := range []string{xpc, filepath.Join(root, "private/var/staged_system_apps/Broken.app")} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	cache := filepath.Join(xpc, "launchd.plist")
	const lsdKey = "/System/Library/LaunchDaemons/com.apple.lsd.plist"
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{
		lsdKey: map[string]any{"Label": "com.apple.lsd", "Program": "/usr/libexec/lsd"},
		packageJobKey + "org.example.daemon.plist": map[string]any{
			"Label": "org.example.daemon", "Program": "/var/jb/usr/libexec/exampled", "RunAtLoad": true},
	}}); err != nil {
		t.Fatal(err)
	}
	// And a list of the daemons tweaks ask for, of a tweak that is no longer there.
	tweaks := filepath.Join(root, "private/var/jb/usr/lib/TweakInject")
	list := filepath.Join(root, tweakDaemonsPath)
	for _, d := range []string{tweaks, filepath.Dir(list)} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(list, []byte("akd\nmediaserverd\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(tweaks, "Left.plist"), []byte(`{ Filter = { Executables = ( akd ); }; }`), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(tweaks, "Left.dylib"), nil, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := jobCmd([]string{"-root", root, "-packages"}); err == nil {
		t.Fatal("the broken staged app went unreported")
	}
	if raw, err := os.ReadFile(list); err != nil || string(raw) != "akd\n" {
		t.Errorf("list after a failed preparation = %q, %v", raw, err)
	}
	if err := jobCmd([]string{"-root", root}); err == nil {
		t.Fatal("the broken staged app went unreported")
	}
	if _, err := os.Stat(list); !os.IsNotExist(err) {
		t.Error("the list is still there with packages off", err)
	}
	raw, err := os.ReadFile(cache)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	lds := doc["LaunchDaemons"].(map[string]any)
	if _, there := lds[packageJobKey+"org.example.daemon.plist"]; there {
		t.Error("the package's daemon is still registered")
	}
	if _, there := lds[lsdKey]; !there {
		t.Error("the system's job is gone")
	}
}

func TestSyncTweakDaemons(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "private/var/jb/usr/lib/TweakInject")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	list := filepath.Join(root, tweakDaemonsPath)
	tweak := func(name, filter string, library bool) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, name+".plist"), []byte(filter), 0o644); err != nil {
			t.Fatal(err)
		}
		if library {
			if err := os.WriteFile(filepath.Join(dir, name+".dylib"), nil, 0o755); err != nil {
				t.Fatal(err)
			}
		}
	}
	// No tweak: no list.
	if err := syncTweakDaemons(root, true); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(list); !os.IsNotExist(err) {
		t.Fatal("a list without tweaks", err)
	}

	// As tweaks write them: the old text form, and XML.
	tweak("Apps", `{ Filter = { Bundles = ( "com.apple.springboard" ); }; }`, true)
	tweak("Daemons", `{ Filter = { Executables = ( mediaserverd, "akd", launchd, "idroid-installd", "a/b", "" ); }; }`, true)
	tweak("Xml", `<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>Filter</key><dict>
<key>Executables</key><array><string>akd</string><string>backboardd</string></array></dict></dict></plist>`, true)
	tweak("NoLibrary", `{ Filter = { Executables = ( locationd ); }; }`, false)
	tweak("Broken", `{ Filter = `, true)
	for range 2 {
		if err := syncTweakDaemons(root, true); err != nil {
			t.Fatal(err)
		}
		raw, err := os.ReadFile(list)
		if err != nil || string(raw) != "akd\nbackboardd\nmediaserverd\n" {
			t.Fatalf("list = %q, %v", raw, err)
		}
	}
	// The setting off: no list, and none to remove the next time.
	for range 2 {
		if err := syncTweakDaemons(root, false); err != nil {
			t.Fatal(err)
		}
		if _, err := os.Stat(list); !os.IsNotExist(err) {
			t.Fatal("a list with packages off", err)
		}
	}
}

func TestPackageJobsAndTweakDaemonsConfineRootAndSkipFIFOs(t *testing.T) {
	root := t.TempDir()
	outside := t.TempDir()

	// Prepare a valid launchd.plist and outside decoy plist/tweak.
	xpc := filepath.Join(root, "System/Library/xpc")
	jobs := filepath.Join(root, "private/var/jb/Library/LaunchDaemons")
	tweaks := filepath.Join(root, "private/var/jb/usr/lib/TweakInject")
	for _, d := range []string{xpc, jobs, tweaks} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	cache := filepath.Join(xpc, "launchd.plist")
	const lsdKey = "/System/Library/LaunchDaemons/com.apple.lsd.plist"
	if err := writePlist(cache, map[string]any{"LaunchDaemons": map[string]any{
		lsdKey: map[string]any{"Label": "com.apple.lsd", "Program": "/usr/libexec/lsd"},
	}}); err != nil {
		t.Fatal(err)
	}
	outsideJob := filepath.Join(outside, "outside.plist")
	if err := writePlist(outsideJob, map[string]any{"Label": "org.example.outside", "Program": "/var/jb/bin/x"}); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideJob, filepath.Join(jobs, "sym.plist")); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Mkfifo(filepath.Join(jobs, "fifo.plist"), 0o600); err != nil {
		t.Fatal(err)
	}
	hugePayload := strings.Repeat("a", packageJobMaxSize+1)
	if err := writePlist(filepath.Join(jobs, "huge.plist"), map[string]any{
		"Label":   "org.example.huge",
		"Program": "/var/jb/bin/" + hugePayload,
	}); err != nil {
		t.Fatal(err)
	}
	if err := syncPackageJobs(root, true); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(cache)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	if lds := doc["LaunchDaemons"].(map[string]any); len(lds) != 1 {
		t.Fatalf("expected only firmware job, got %v", reflect.ValueOf(lds).MapKeys())
	}

	// Symlinked LaunchDaemons directory must not pull jobs from outside root.
	symRoot := t.TempDir()
	symXpc := filepath.Join(symRoot, "System/Library/xpc")
	jbLib := filepath.Join(symRoot, "private/var/jb/Library")
	for _, d := range []string{symXpc, jbLib} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	symCache := filepath.Join(symXpc, "launchd.plist")
	if err := writePlist(symCache, map[string]any{"LaunchDaemons": map[string]any{
		lsdKey: map[string]any{"Label": "com.apple.lsd", "Program": "/usr/libexec/lsd"},
	}}); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(jbLib, "LaunchDaemons")); err != nil {
		t.Fatal(err)
	}
	if err := syncPackageJobs(symRoot, true); err != nil {
		t.Fatal(err)
	}
	raw, err = os.ReadFile(symCache)
	if err != nil {
		t.Fatal(err)
	}
	doc = nil
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		t.Fatal(err)
	}
	if lds := doc["LaunchDaemons"].(map[string]any); len(lds) != 1 {
		t.Fatalf("symlinked LaunchDaemons escaped root: %v", reflect.ValueOf(lds).MapKeys())
	}

	// Symlinked launchd.plist and FIFO launchd.plist must fail instead of following/blocking.
	badCacheRoot := t.TempDir()
	badXpc := filepath.Join(badCacheRoot, "System/Library/xpc")
	if err := os.MkdirAll(badXpc, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideJob, filepath.Join(badXpc, "launchd.plist")); err != nil {
		t.Fatal(err)
	}
	if err := syncPackageJobs(badCacheRoot, true); err == nil {
		t.Fatal("symlinked launchd.plist was accepted")
	}
	if err := os.Remove(filepath.Join(badXpc, "launchd.plist")); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Mkfifo(filepath.Join(badXpc, "launchd.plist"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := syncPackageJobs(badCacheRoot, true); err == nil {
		t.Fatal("FIFO launchd.plist was accepted")
	}

	// Tweak filters: skip symlinked plist, FIFO plist, and symlinked DynamicLibraries escaping root.
	outsideTweak := filepath.Join(outside, "Escape.plist")
	if err := os.WriteFile(outsideTweak, []byte(`{ Filter = { Executables = ( escapedd ); }; }`), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(outside, "Escape.dylib"), nil, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideTweak, filepath.Join(tweaks, "Sym.plist")); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(tweaks, "Sym.dylib"), nil, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Mkfifo(filepath.Join(tweaks, "Pipe.plist"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(tweaks, "Pipe.dylib"), nil, 0o755); err != nil {
		t.Fatal(err)
	}
	msDir := filepath.Join(root, "private/var/jb/Library/MobileSubstrate")
	if err := os.MkdirAll(msDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(msDir, "DynamicLibraries")); err != nil {
		t.Fatal(err)
	}
	if err := syncTweakDaemons(root, true); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(root, tweakDaemonsPath)); !os.IsNotExist(err) {
		t.Fatalf("unexpected tweak-daemons created: %v", err)
	}

	// Symlinked tweak-daemons cache file or parent directory must fail safely.
	outsideList := filepath.Join(outside, "tweak-daemons")
	if err := os.WriteFile(outsideList, []byte("keep\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	list := filepath.Join(root, tweakDaemonsPath)
	if err := os.MkdirAll(filepath.Dir(list), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outsideList, list); err != nil {
		t.Fatal(err)
	}
	if err := syncTweakDaemons(root, false); err == nil {
		t.Fatal("symlinked tweak-daemons was accepted")
	}
	if raw, err := os.ReadFile(outsideList); err != nil || string(raw) != "keep\n" {
		t.Fatalf("outside tweak-daemons modified: %q, %v", raw, err)
	}
	symCacheRoot := t.TempDir()
	cachesDir := filepath.Join(symCacheRoot, "System/Library/Caches")
	if err := os.MkdirAll(cachesDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(cachesDir, "idroid")); err != nil {
		t.Fatal(err)
	}
	if err := syncTweakDaemons(symCacheRoot, false); err == nil {
		t.Fatal("symlinked System/Library/Caches/idroid was accepted")
	}

	// Valid filter beside a dangling dylib symlink must not qualify for injection.
	danglingRoot := t.TempDir()
	danglingTweaks := filepath.Join(danglingRoot, "private/var/jb/usr/lib/TweakInject")
	if err := os.MkdirAll(danglingTweaks, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(danglingTweaks, "Dangling.plist"), []byte(`{ Filter = { Executables = ( danglingd ); }; }`), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(danglingTweaks, "missing.dylib"), filepath.Join(danglingTweaks, "Dangling.dylib")); err != nil {
		t.Fatal(err)
	}
	if err := syncTweakDaemons(danglingRoot, true); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(danglingRoot, tweakDaemonsPath)); !os.IsNotExist(err) {
		t.Fatalf("dangling dylib symlink qualified tweak-daemons: %v", err)
	}

	// Oversized regular tweak-daemons cache must be replaced (when enabled) or removed (when disabled / empty).
	bigCacheRoot := t.TempDir()
	bigList := filepath.Join(bigCacheRoot, tweakDaemonsPath)
	bigTweaks := filepath.Join(bigCacheRoot, "private/var/jb/usr/lib/TweakInject")
	for _, d := range []string{filepath.Dir(bigList), bigTweaks} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(bigList, bytes.Repeat([]byte("stale\n"), packageJobMaxSize/6+10), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := syncTweakDaemons(bigCacheRoot, false); err != nil {
		t.Fatalf("disable sync with oversized cache failed: %v", err)
	}
	if _, err := os.Stat(bigList); !os.IsNotExist(err) {
		t.Fatalf("oversized cache was not removed when disabled: %v", err)
	}
	if err := os.WriteFile(bigList, bytes.Repeat([]byte("stale\n"), packageJobMaxSize/6+10), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := syncTweakDaemons(bigCacheRoot, true); err != nil {
		t.Fatalf("enable sync (no tweaks) with oversized cache failed: %v", err)
	}
	if _, err := os.Stat(bigList); !os.IsNotExist(err) {
		t.Fatalf("oversized cache was not removed with no tweaks: %v", err)
	}
	if err := os.WriteFile(bigList, bytes.Repeat([]byte("stale\n"), packageJobMaxSize/6+10), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(bigTweaks, "Valid.plist"), []byte(`{ Filter = { Executables = ( validd ); }; }`), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(bigTweaks, "Valid.dylib"), nil, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := syncTweakDaemons(bigCacheRoot, true); err != nil {
		t.Fatalf("enable sync with oversized cache failed: %v", err)
	}
	if got, err := os.ReadFile(bigList); err != nil || string(got) != "validd\n" {
		t.Fatalf("oversized cache not replaced: %q, %v", got, err)
	}
}

func TestSyncTweakDaemonsSafety(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "private/var/jb/usr/lib/TweakInject")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	outside := filepath.Join(t.TempDir(), "outside.plist")
	if err := writePlist(outside, map[string]any{
		"Filter": map[string]any{"Executables": []any{"secretdaemon"}},
	}); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(dir, "Outside.plist")); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "Outside.dylib"), nil, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := writePlist(filepath.Join(dir, "Ctrl.plist"), map[string]any{
		"Filter": map[string]any{"Executables": []any{"bad\rname", "bad\x00name", "goodd"}},
	}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "Ctrl.dylib"), nil, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := syncTweakDaemons(root, true); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(filepath.Join(root, tweakDaemonsPath))
	if err != nil || string(raw) != "goodd\n" {
		t.Fatalf("tweak-daemons = %q, %v (want %q)", raw, err, "goodd\n")
	}
}
