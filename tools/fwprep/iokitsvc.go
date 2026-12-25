// SPDX-License-Identifier: GPL-3.0-or-later

package main

// IOKit services of packages (experimental; kernel/iokit_package.h has the other half).
// A package of the rootless bootstrap publishes an IOKit service with a manifest, a
// property list in /var/jb/Library/idroid/IOKitServices:
//
//	IOClass            the service's class, by which clients match it (required)
//	Socket             the Unix socket, under /var/jb, on which the package's daemon answers
//	                   what clients ask of the service (required)
//	IOUserClientClass  the class of its connections (IOClass + "UserClient" if absent)
//	Properties         the service's other properties: strings, integers, booleans, data,
//	                   arrays and dictionaries of them
//	LaunchDaemons      labels of the firmware's jobs that fwprep disables for want of this
//	                   service (launchd.go, launchdDisabledLabels) and that are to run
//	                   again with it, on demand as the firmware's other daemons do
//
// `fwprep job -packages`, which the app runs before a boot with the Sileo setting on,
// makes of the manifests the file ikernel reads when a process first asks for the
// registry; without -packages the file is removed. ikernel has no reader of property
// lists, and decides itself which classes the system already has: a manifest for one of
// those is left out there.

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"github.com/blacktop/go-plist"
	"golang.org/x/sys/unix"
)

const (
	packageServiceDir           = "/var/jb/Library/idroid/IOKitServices"
	packageServicesPath         = "System/Library/Caches/idroid/package-services.bin"
	packageServicesCacheMaxSize = 16 << 20
	// A manifest is small; so is a class's name, and a socket's path has to fit an address.
	packageServiceMaxSize = 256 << 10
	packageServiceMaxName = 127
	packageServiceMaxPath = 100
)

var (
	errPkgSvcNotRegular = errors.New("not a regular file")
	errPkgSvcTooLarge   = errors.New("file exceeds size limit")
)

func iokitOpenNoFollowDir(root, rel string) (int, error) {
	fd, err := unix.Open(root, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return -1, err
	}
	for _, part := range strings.Split(rel, "/") {
		if part == "" || part == "." {
			continue
		}
		if part == ".." {
			unix.Close(fd)
			return -1, fmt.Errorf("invalid path component %q", part)
		}
		next, err := unix.Openat(fd, part, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
		unix.Close(fd)
		if err != nil {
			return -1, err
		}
		fd = next
	}
	return fd, nil
}

func iokitMkdirNoFollow(root, rel string) (int, error) {
	fd, err := unix.Open(root, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return -1, err
	}
	for _, part := range strings.Split(rel, "/") {
		if part == "" || part == "." {
			continue
		}
		if part == ".." {
			unix.Close(fd)
			return -1, fmt.Errorf("invalid path component %q", part)
		}
		if err := unix.Mkdirat(fd, part, 0o755); err != nil && !errors.Is(err, unix.EEXIST) {
			unix.Close(fd)
			return -1, err
		}
		next, err := unix.Openat(fd, part, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
		unix.Close(fd)
		if err != nil {
			return -1, err
		}
		fd = next
	}
	return fd, nil
}

func iokitReadRegularAt(dirfd int, name string, maxSize int64) ([]byte, error) {
	if name == "" || name == "." || name == ".." || strings.ContainsAny(name, "/\x00") {
		return nil, fmt.Errorf("invalid file name %q", name)
	}
	fd, err := unix.Openat(dirfd, name, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	f := os.NewFile(uintptr(fd), name)
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if !st.Mode().IsRegular() {
		return nil, errPkgSvcNotRegular
	}
	if maxSize > 0 && st.Size() > maxSize {
		return nil, errPkgSvcTooLarge
	}
	if maxSize <= 0 {
		return io.ReadAll(f)
	}
	raw, err := io.ReadAll(io.LimitReader(f, maxSize+1))
	if err != nil {
		return nil, err
	}
	if int64(len(raw)) > maxSize {
		return nil, errPkgSvcTooLarge
	}
	return raw, nil
}

func iokitWriteAtomicAt(dirfd int, name string, data []byte, perm uint32) error {
	var rnd [8]byte
	if _, err := rand.Read(rnd[:]); err != nil {
		return err
	}
	tmp := "." + name + ".tmp." + hex.EncodeToString(rnd[:])
	fd, err := unix.Openat(dirfd, tmp, unix.O_WRONLY|unix.O_CREAT|unix.O_EXCL|unix.O_NOFOLLOW|unix.O_CLOEXEC, perm)
	if err != nil {
		return err
	}
	f := os.NewFile(uintptr(fd), tmp)
	if _, err := f.Write(data); err != nil {
		f.Close()
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	if err := f.Chmod(os.FileMode(perm)); err != nil {
		f.Close()
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	if err := f.Close(); err != nil {
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	if err := unix.Renameat(dirfd, tmp, dirfd, name); err != nil {
		_ = unix.Unlinkat(dirfd, tmp, 0)
		return err
	}
	return nil
}

// What a manifest may not set among Properties: they are the service's identity, set from
// its other keys.
var packageServiceOwnKeys = map[string]bool{
	"IOClass": true, "IOProviderClass": true, "IOMatchCategory": true, "IOUserClientClass": true,
}

type packageService struct {
	class, socket string
	props         vDict
	jobs          []string // the firmware's jobs it brings back
}

func isClassName(s string) bool {
	if s == "" || len(s) > packageServiceMaxName {
		return false
	}
	for _, c := range s {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == '-') {
			return false
		}
	}
	return true
}

// registryValue is a property list's value as the registry has it. Dictionaries keep the
// order of their keys' names, so the same manifest makes the same file.
func registryValue(v any, depth int) (value, error) {
	if depth > 8 {
		return nil, fmt.Errorf("nested too deep")
	}
	switch x := v.(type) {
	case string:
		return vStr(x), nil
	case []byte:
		return vData(x), nil
	case bool:
		return vBool(x), nil
	case uint64:
		return vNum(x), nil
	case int64:
		return vNum(uint64(x)), nil
	case []any:
		out := vArray{}
		for _, item := range x {
			e, err := registryValue(item, depth+1)
			if err != nil {
				return nil, err
			}
			out = append(out, e)
		}
		return out, nil
	case map[string]any:
		keys := make([]string, 0, len(x))
		for k := range x {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		out := vDict{}
		for _, k := range keys {
			e, err := registryValue(x[k], depth+1)
			if err != nil {
				return nil, fmt.Errorf("%s: %w", k, err)
			}
			out = append(out, kv{k, e})
		}
		return out, nil
	}
	return nil, fmt.Errorf("a value of a kind the registry does not have (%T)", v)
}

func readPackageServiceAt(dirfd int, name string) (*packageService, error) {
	raw, err := iokitReadRegularAt(dirfd, name, packageServiceMaxSize)
	if err != nil {
		if errors.Is(err, errPkgSvcNotRegular) || errors.Is(err, errPkgSvcTooLarge) || errors.Is(err, unix.ELOOP) {
			return nil, fmt.Errorf("not a manifest's file")
		}
		return nil, err
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return nil, fmt.Errorf("not a property list: %w", err)
	}
	class, _ := doc["IOClass"].(string)
	if !isClassName(class) {
		return nil, fmt.Errorf("no IOClass that is a class's name")
	}
	client, there := doc["IOUserClientClass"].(string)
	if !there {
		client = class + "UserClient"
	}
	if !isClassName(client) {
		return nil, fmt.Errorf("IOUserClientClass is not a class's name")
	}
	socket, _ := doc["Socket"].(string)
	if !strings.HasPrefix(socket, "/var/jb/") || len(socket) > packageServiceMaxPath ||
		filepath.Clean(socket) != socket || strings.ContainsRune(socket, 0) {
		return nil, fmt.Errorf("no Socket that is a path under /var/jb")
	}
	props := vDict{{"IOClass", vStr(class)}, {"IOProviderClass", vStr("IOResources")},
		{"IOMatchCategory", vStr(class)}, {"IOUserClientClass", vStr(client)}}
	if more, there := doc["Properties"]; there {
		dict, ok := more.(map[string]any)
		if !ok {
			return nil, fmt.Errorf("Properties is not a dictionary")
		}
		v, err := registryValue(dict, 0)
		if err != nil {
			return nil, fmt.Errorf("Properties: %w", err)
		}
		for _, e := range v.(vDict) {
			if packageServiceOwnKeys[e.k] {
				return nil, fmt.Errorf("Properties sets %s", e.k)
			}
			props = append(props, e)
		}
	}
	var jobs []string
	if list, there := doc["LaunchDaemons"]; there {
		labels, ok := list.([]any)
		if !ok {
			return nil, fmt.Errorf("LaunchDaemons is not an array")
		}
		for _, l := range labels {
			label, ok := l.(string)
			if !ok || label == "" {
				return nil, fmt.Errorf("LaunchDaemons has what is not a label")
			}
			jobs = append(jobs, label)
		}
	}
	return &packageService{class: class, socket: socket, props: props, jobs: jobs}, nil
}

// packageServices reads the manifests, in their files' order. Of two for one class the
// first is kept.
func packageServices(root string) []*packageService {
	rel := filepath.ToSlash(filepath.Join("private", strings.TrimPrefix(packageServiceDir, "/")))
	dirfd, err := iokitOpenNoFollowDir(root, rel)
	if err != nil {
		if errors.Is(err, unix.ELOOP) {
			fmt.Printf("package services left out: %s contains a symbolic link\n", packageServiceDir)
		}
		return nil
	}
	dirFile := os.NewFile(uintptr(dirfd), rel)
	defer dirFile.Close()
	entries, err := dirFile.ReadDir(-1)
	if err != nil {
		return nil
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].Name() < entries[j].Name() })
	var out []*packageService
	classes := map[string]string{}
	for _, e := range entries {
		name := e.Name()
		if !strings.HasSuffix(name, ".plist") {
			continue
		}
		svc, err := readPackageServiceAt(int(dirFile.Fd()), name)
		if err != nil {
			fmt.Printf("package service %s left out: %v\n", name, err)
			continue
		}
		if first, taken := classes[svc.class]; taken {
			fmt.Printf("package service %s left out: the class %s is %s's\n", name, svc.class, first)
			continue
		}
		classes[svc.class] = name
		out = append(out, svc)
		fmt.Printf("package service %s: %s on %s\n", name, svc.class, svc.socket)
	}
	return out
}

// syncPackageServices writes the file of the packages' services (enable), or removes it.
// It returns the firmware's jobs those services bring back: of the labels the manifests
// name, the ones fwprep disables on this kind of device. No other job is a package's to
// change.
func syncPackageServices(root string, enable bool) (map[string]bool, error) {
	var want []byte
	restored := map[string]bool{}
	if enable {
		services := packageServices(root)
		disabled := map[string]bool{}
		for _, l := range disabledLabels(isWatch(root)) {
			disabled[l] = true
		}
		list := vArray{}
		for _, s := range services {
			list = append(list, vDict{{"class", vStr(s.class)}, {"socket", vStr(s.socket)}, {"props", s.props}})
			for _, label := range s.jobs {
				if !disabled[label] {
					fmt.Printf("package service %s: %s is not a job fwprep disables\n", s.class, label)
					continue
				}
				if !restored[label] {
					fmt.Printf("package service %s: brings back %s\n", s.class, label)
				}
				restored[label] = true
			}
		}
		if len(services) > 0 {
			want = serializeRegistry(vDict{{"services", list}})
		}
	}
	return restored, writePackageServices(root, want)
}

func writePackageServices(root string, want []byte) error {
	dirRel := filepath.ToSlash(filepath.Dir(packageServicesPath))
	base := filepath.Base(packageServicesPath)
	cacheFD, err := iokitOpenNoFollowDir(root, dirRel)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			return err
		}
		if want == nil {
			return nil
		}
		cacheFD, err = iokitMkdirNoFollow(root, dirRel)
		if err != nil {
			return err
		}
		defer unix.Close(cacheFD)
		return iokitWriteAtomicAt(cacheFD, base, want, 0o644)
	}
	defer unix.Close(cacheFD)
	have, err := iokitReadRegularAt(cacheFD, base, packageServicesCacheMaxSize)
	oversized := errors.Is(err, errPkgSvcTooLarge)
	if err != nil && !errors.Is(err, os.ErrNotExist) && !oversized {
		return err
	}
	if want == nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return unix.Unlinkat(cacheFD, base, 0)
	}
	if err == nil && !oversized && bytes.Equal(have, want) {
		return nil
	}
	return iokitWriteAtomicAt(cacheFD, base, want, 0o644)
}

func restoredOnDemand(job map[string]any) bool {
	before := len(job)
	delete(job, "RunAtLoad")
	delete(job, "KeepAlive")
	delete(job, "LaunchEvents")
	return len(job) != before
}

// syncRestoredJobs makes the disabled jobs in launchd's cache the ones CarPlay,
// the watch companion and package services bring back. pruneLaunchdCache leaves
// these jobs out of the firmware cache. Restore them from launchd.plist.orig
// on demand, keeping their Mach services. Write only when the cache changes.
func syncRestoredJobs(root string, restored map[string]bool) error {
	xpcFD, err := iokitOpenNoFollowDir(root, "System/Library/xpc")
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("open System/Library/xpc: %w", err)
	}
	defer unix.Close(xpcFD)
	raw, err := iokitReadRegularAt(xpcFD, "launchd.plist", 0)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("read launchd.plist: %w", err)
	}
	// A cache without its .orig is the firmware's own, which pruneLaunchdCache has yet to
	// keep as that and prune: nothing was brought back into it, and it is not to be changed
	// before it is kept.
	var origStat unix.Stat_t
	if err := unix.Fstatat(xpcFD, "launchd.plist.orig", &origStat, unix.AT_SYMLINK_NOFOLLOW); err != nil {
		return nil
	}
	if origStat.Mode&unix.S_IFMT != unix.S_IFREG {
		return fmt.Errorf("launchd.plist.orig is not a regular file")
	}
	disabled := map[string]bool{}
	there := false
	for _, l := range disabledLabels(isWatch(root)) {
		disabled[l] = true
		// (A label is ASCII, and stored as it is written: most caches have none of them.)
		there = there || bytes.Contains(raw, []byte(l))
	}
	if len(restored) == 0 && !there {
		return nil
	}
	var doc map[string]any
	if _, err := plist.Unmarshal(raw, &doc); err != nil {
		return fmt.Errorf("unmarshal launchd.plist: %w", err)
	}
	lds, ok := doc["LaunchDaemons"].(map[string]any)
	if !ok {
		return fmt.Errorf("launchd.plist has no LaunchDaemons")
	}
	changed := false
	have := map[string]bool{}
	for key, rawJob := range lds {
		job, _ := rawJob.(map[string]any)
		label, _ := job["Label"].(string)
		if !disabled[label] {
			continue
		}
		if restored[label] {
			// A package with this label cannot stand in for the firmware job.
			// syncPackageJobs resolves the conflict once the original is back.
			if isPackageJobKey(key) {
				continue
			}
			if restoredOnDemand(job) {
				changed = true
			}
			have[label] = true
		} else {
			delete(lds, key)
			changed = true
		}
	}
	missing := false
	for label := range restored {
		missing = missing || !have[label]
	}
	if missing {
		origRaw, err := iokitReadRegularAt(xpcFD, "launchd.plist.orig", 0)
		if err != nil {
			return fmt.Errorf("read launchd.plist.orig: %w", err)
		}
		var orig map[string]any
		if _, err := plist.Unmarshal(origRaw, &orig); err != nil {
			return fmt.Errorf("unmarshal launchd.plist.orig: %w", err)
		}
		origJobs, _ := orig["LaunchDaemons"].(map[string]any)
		for key, rawJob := range origJobs {
			job, _ := rawJob.(map[string]any)
			label, _ := job["Label"].(string)
			if !restored[label] || have[label] {
				continue
			}
			restoredOnDemand(job)
			lds[key] = job
			have[label] = true
			changed = true
		}
		for label := range restored {
			if !have[label] {
				fmt.Printf("launchd: the firmware has no job %s to bring back\n", label)
			}
		}
	}
	if !changed {
		return nil
	}
	out, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return fmt.Errorf("marshal launchd.plist: %w", err)
	}
	return iokitWriteAtomicAt(xpcFD, "launchd.plist", out, 0o644)
}
