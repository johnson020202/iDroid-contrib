// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"

	"github.com/blacktop/go-plist"
)

// The app runs `fwprep locale` before each boot with Android's settings, so that iOS keeps
// this device's language, region and clock format (prepareData leaves en-US; the time zone
// is GuestFiles'). Each setting is written only when Android's has changed since it was
// last written (localeStamp), so a choice made in iOS's own Settings stays until Android's
// changes.

const localeStamp = "private/var/idroid/locale.json"

type localeSettings struct {
	// Only undo a UK sales region set by fwprep, never a pre-existing one.
	UKPhone   bool     `json:"ukPhone,omitempty"`
	Locale    string   `json:"locale,omitempty"`
	Languages []string `json:"languages,omitempty"`
	Hour24    string   `json:"hour24,omitempty"` // "yes", "no", "": not said
	Dark      string   `json:"dark,omitempty"`   // "yes", "no", "auto": by the time of day, "": not said
	// Accessibility, from Android's display and accessibility settings.
	TextSize     string `json:"textsize,omitempty"`     // a UIContentSizeCategory name; "": not said
	ReduceMotion string `json:"reducemotion,omitempty"` // "yes", "no", "": not said
	BoldText     string `json:"boldtext,omitempty"`     // "yes", "no", "": not said
	// Not Android's: "yes" while the boot draws on the CPU (Locales.java), "no" on the GPU.
	ReduceTransparency string `json:"reducetransparency,omitempty"` // "yes", "no", "": not said
	// Keyboards for Android's languages (input modes such as de_DE), added to iOS's.
	Keyboards []string `json:"keyboards,omitempty"`
}

var kbName = regexp.MustCompile(`^[a-z]{2,3}_[A-Z]{2}$`)

// textSizes are the content size categories iOS's Text Size and Larger Text settings choose
// from (UIKit's preferred content size category, as com.apple.UIKit keeps it).
var textSizes = map[string]bool{
	"UICTContentSizeCategoryXS": true, "UICTContentSizeCategoryS": true, "UICTContentSizeCategoryM": true,
	"UICTContentSizeCategoryL": true, "UICTContentSizeCategoryXL": true, "UICTContentSizeCategoryXXL": true,
	"UICTContentSizeCategoryXXXL": true, "UICTContentSizeCategoryAccessibilityM": true,
	"UICTContentSizeCategoryAccessibilityL": true, "UICTContentSizeCategoryAccessibilityXL": true,
	"UICTContentSizeCategoryAccessibilityXXL": true, "UICTContentSizeCategoryAccessibilityXXXL": true,
}

var (
	locName  = regexp.MustCompile(`^[A-Za-z]{2,8}([_-][A-Za-z0-9]{1,8})*(@[A-Za-z0-9=;\-]+)?$`)
	langName = regexp.MustCompile(`^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$`)
)

func (s localeSettings) valid() error {
	if s.Locale != "" && !locName.MatchString(s.Locale) {
		return fmt.Errorf("locale %q", s.Locale)
	}
	for _, l := range s.Languages {
		if !langName.MatchString(l) {
			return fmt.Errorf("language %q", l)
		}
	}
	for _, k := range s.Keyboards {
		if !kbName.MatchString(k) {
			return fmt.Errorf("keyboard %q", k)
		}
	}
	if s.TextSize != "" && !textSizes[s.TextSize] {
		return fmt.Errorf("text size %q", s.TextSize)
	}
	if s.Dark == "auto" {
		s.Dark = "" // checked with the rest without its third value
	}
	for _, v := range []string{s.Hour24, s.Dark, s.ReduceMotion, s.BoldText, s.ReduceTransparency} {
		if v != "" && v != "yes" && v != "no" {
			return fmt.Errorf("%q is not yes or no", v)
		}
	}
	return nil
}

// localeParentDir walks relDir under root via os.Lstat so symlinks and non-directories
// cannot redirect reads or writes outside root.
func localeParentDir(root, relDir string, create bool) (string, bool, error) {
	cur := root
	for _, part := range strings.Split(relDir, "/") {
		if part == "" {
			continue
		}
		cur = filepath.Join(cur, part)
		info, err := os.Lstat(cur)
		if os.IsNotExist(err) {
			if !create {
				return "", false, nil
			}
			if err := os.Mkdir(cur, 0o755); err != nil {
				return "", false, err
			}
			continue
		}
		if err != nil {
			return "", false, err
		}
		if !info.IsDir() {
			return "", false, fmt.Errorf("%s: not a real directory", relDir)
		}
	}
	return cur, true, nil
}

func readRegularNoFollow(path string) ([]byte, error) {
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, fmt.Errorf("%s: not a regular file", path)
	}
	return io.ReadAll(f)
}

func writePlistAtomicNew(path string, doc map[string]any) error {
	data, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return err
	}
	dir := filepath.Dir(path)
	base := filepath.Base(path)
	var f *os.File
	var tmp string
	for range 16 {
		var rnd [8]byte
		if _, err := rand.Read(rnd[:]); err != nil {
			return err
		}
		tmp = filepath.Join(dir, base+".tmp-"+hex.EncodeToString(rnd[:]))
		f, err = os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL|syscall.O_NOFOLLOW, 0o644)
		if err == nil {
			break
		}
		if !os.IsExist(err) {
			return err
		}
	}
	if f == nil {
		return fmt.Errorf("%s: cannot allocate temporary file", path)
	}
	defer os.Remove(tmp)
	_, writeErr := f.Write(data)
	var syncErr error
	if writeErr == nil {
		syncErr = f.Sync()
	}
	closeErr := f.Close()
	if writeErr != nil {
		return writeErr
	}
	if syncErr != nil {
		return syncErr
	}
	if closeErr != nil {
		return closeErr
	}
	return os.Rename(tmp, path)
}

// applyLocale records each completed preference group before attempting the next.
// A later failure must allow both retrying and switching back to the old settings.
func applyLocale(root string, want localeSettings) error {
	if err := want.valid(); err != nil {
		return err
	}
	stampDir, _, err := localeParentDir(root, filepath.ToSlash(filepath.Dir(localeStamp)), true)
	if err != nil {
		return err
	}
	var last localeSettings
	stamp := filepath.Join(stampDir, filepath.Base(localeStamp))
	if raw, err := readRegularNoFollow(stamp); err == nil {
		json.Unmarshal(raw, &last) // a bad stamp: everything is written again
	} else if !os.IsNotExist(err) {
		return err
	}
	next := last // Omitted settings keep their stamps and any choices made in iOS.
	const prefsRel = "private/var/mobile/Library/Preferences"
	prefs, prefsExist, err := localeParentDir(root, prefsRel, false)
	if err != nil {
		return err
	}
	ensurePrefs := func() (string, error) {
		if prefsExist {
			return prefs, nil
		}
		dir, _, err := localeParentDir(root, prefsRel, true)
		if err != nil {
			return "", err
		}
		prefs, prefsExist = dir, true
		return dir, nil
	}
	global := map[string]any{}
	if want.Locale != "" && want.Locale != last.Locale {
		global["AppleLocale"] = want.Locale
		next.Locale = want.Locale
	}
	if len(want.Languages) > 0 && strings.Join(want.Languages, ",") != strings.Join(last.Languages, ",") {
		langs := make([]any, len(want.Languages))
		for i, l := range want.Languages {
			langs[i] = l
		}
		global["AppleLanguages"] = langs
		next.Languages = want.Languages
	}
	if want.Hour24 != "" && want.Hour24 != last.Hour24 {
		global["AppleICUForce24HourTime"] = want.Hour24 == "yes"
		global["AppleICUForce12HourTime"] = want.Hour24 == "no"
		next.Hour24 = want.Hour24
	}
	keyboardsChanged := len(want.Keyboards) > 0 && strings.Join(want.Keyboards, ",") != strings.Join(last.Keyboards, ",")
	if keyboardsChanged {
		next.Keyboards = want.Keyboards
		// Settings > General > Keyboard > Keyboards: the ones there stay, Android's are added.
		var have []any
		if prefsExist {
			if raw, err := readRegularNoFollow(filepath.Join(prefs, ".GlobalPreferences.plist")); err == nil {
				doc := map[string]any{}
				if _, err := plist.Unmarshal(raw, &doc); err == nil {
					have, _ = doc["AppleKeyboards"].([]any)
				}
			} else if !os.IsNotExist(err) {
				return err
			}
		}
		seeded := len(have) == 0
		if seeded {
			// None set yet: iOS's own defaults, which a list replaces, come first.
			have = []any{"en_US", "emoji@sw=Emoji"}
		}
		kbs := append([]any{}, have...)
		for _, k := range want.Keyboards {
			found := false
			for _, h := range kbs {
				if hs, ok := h.(string); ok && (hs == k || strings.HasPrefix(hs, k+"@")) {
					found = true
					break
				}
			}
			if !found {
				kbs = append(kbs, k)
			}
		}
		if seeded || len(kbs) != len(have) {
			global["AppleKeyboards"] = kbs
			global["AppleKeyboardsExpanded"] = 1
		}
	}
	if len(global) > 0 {
		dir, err := ensurePrefs()
		if err != nil {
			return err
		}
		if err := mergePlist(filepath.Join(dir, ".GlobalPreferences.plist"), global); err != nil {
			return err
		}
	}
	if len(global) > 0 || keyboardsChanged {
		if err := writeLocaleStamp(root, next); err != nil {
			return err
		}
	}
	if want.Dark != "" && want.Dark != last.Dark {
		// UIKit's appearance setting (Settings > Display & Brightness): 1 light, 2 dark,
		// Automatic from 100 (the one last chosen kept as MostRecentAutomaticMode).
		var mode any
		switch want.Dark {
		case "no":
			mode = 1
		case "yes":
			mode = 2
		default: // auto: an Automatic already there stays, with whatever schedule it has
			style := map[string]any{}
			if prefsExist {
				if raw, err := readRegularNoFollow(filepath.Join(prefs, "com.apple.uikitservices.userInterfaceStyleMode.plist")); err == nil {
					plist.Unmarshal(raw, &style) // one that cannot be read: mergePlist says so
				} else if !os.IsNotExist(err) {
					return err
				}
			}
			if m, ok := style["UserInterfaceStyleMode"].(uint64); !ok || m == 1 || m == 2 {
				mode = uint64(100)
				if m, ok := style["MostRecentAutomaticMode"].(uint64); ok {
					mode = m
				}
			}
		}
		if mode != nil {
			dir, err := ensurePrefs()
			if err != nil {
				return err
			}
			if err := mergePlist(filepath.Join(dir, "com.apple.uikitservices.userInterfaceStyleMode.plist"),
				map[string]any{"UserInterfaceStyleMode": mode}); err != nil {
				return err
			}
		}
		next.Dark = want.Dark
		if err := writeLocaleStamp(root, next); err != nil {
			return err
		}
	}
	if want.TextSize != "" && want.TextSize != last.TextSize {
		// Settings > Display & Brightness > Text Size, and Accessibility's Larger Text.
		dir, err := ensurePrefs()
		if err != nil {
			return err
		}
		if err := mergePlist(filepath.Join(dir, "com.apple.UIKit.plist"),
			map[string]any{"UIPreferredContentSizeCategoryName": want.TextSize}); err != nil {
			return err
		}
		next.TextSize = want.TextSize
		if err := writeLocaleStamp(root, next); err != nil {
			return err
		}
	}
	ax := map[string]any{}
	if want.ReduceMotion != "" && want.ReduceMotion != last.ReduceMotion {
		ax["ReduceMotionEnabled"] = want.ReduceMotion == "yes"
	}
	if want.BoldText != "" && want.BoldText != last.BoldText {
		ax["EnhancedTextLegibilityEnabled"] = want.BoldText == "yes"
	}
	// Reduce Transparency (Settings > Accessibility > Display & Text Size), the key beside
	// ReduceMotionEnabled in libAccessibility's. "no" is written only to undo a "yes" of
	// this: off is iOS's default, and a first "no" would turn off one chosen in iOS.
	if want.ReduceTransparency != "" && want.ReduceTransparency != last.ReduceTransparency &&
		(want.ReduceTransparency == "yes" || last.ReduceTransparency == "yes") {
		ax["EnhancedBackgroundContrastEnabled"] = want.ReduceTransparency == "yes"
	}
	if len(ax) > 0 {
		dir, err := ensurePrefs()
		if err != nil {
			return err
		}
		if err := mergePlist(filepath.Join(dir, "com.apple.Accessibility.plist"), ax); err != nil {
			return err
		}
	}
	if want.ReduceMotion != "" {
		next.ReduceMotion = want.ReduceMotion
	}
	if want.BoldText != "" {
		next.BoldText = want.BoldText
	}
	if want.ReduceTransparency != "" {
		next.ReduceTransparency = want.ReduceTransparency
	}
	if err := writeLocaleStamp(root, next); err != nil {
		return err
	}
	// A registry refresh can restore the original sales region even when the
	// locale stamp is current. Partial updates (e.g. transparency) leave it alone.
	if uk := ukLocale(want.Locale); want.Locale != "" && (uk || last.UKPhone) {
		owned, err := syncPhoneRegion(root, uk, next)
		if err != nil {
			return fmt.Errorf("phone sales region: %w", err)
		}
		if owned != next.UKPhone {
			next.UKPhone = owned
			return writeLocaleStamp(root, next)
		}
	}
	return nil
}

func writeLocaleStamp(root string, settings localeSettings) error {
	raw, err := json.Marshal(settings)
	if err != nil {
		return err
	}
	return writeFileAtomic(filepath.Join(root, localeStamp), raw)
}

// The first country subtag follows the language and optional script.
// Locales.iosLocale uses an underscore, while the CLI also accepts BCP 47.
func ukLocale(locale string) bool {
	base, _, _ := strings.Cut(locale, "@")
	parts := strings.Split(strings.ReplaceAll(base, "-", "_"), "_")
	if len(parts) > 2 && len(parts[1]) == 4 {
		parts = parts[1:]
	}
	return len(parts) > 1 && strings.EqualFold(parts[1], "GB")
}

// Settings and the emoji keyboard use the iPhone's sales region even with
// AppleLocale set. Only switch between our stock MPUX3 and its UK variant.
// Leave other devices and custom model/region combinations alone.
func syncPhoneRegion(root string, uk bool, next localeSettings) (bool, error) {
	path := filepath.Join(root, registryDir, registryFile)
	reg, err := readRegistry(path)
	if os.IsNotExist(err) {
		return next.UKPhone, nil
	}
	if err != nil {
		return false, err
	}
	_, nodes, _ := registryNodes(reg)
	for _, child := range nodes {
		node, _, _ := registryNodes(child)
		if name, _ := node.get("name"); name != vStr("device-tree") {
			continue
		}
		raw, _ := node.get("props")
		props, _ := raw.(vDict)
		data := func(key string) string {
			v, _ := props.get(key)
			b, _ := v.(vData)
			return string(b)
		}
		if data("model") != phoneModel+"\x00" || data("model-number") != string(fills["model-number"]) {
			return false, nil
		}
		from, to := string(fills["region-info"]), "B/A\x00"
		oldModel, newModel := string(fills["regulatory-model-number"]), "A2882\x00"
		if !uk {
			from, to = to, from
			oldModel, newModel = newModel, oldModel
		}
		atTarget := data("region-info") == to && data("regulatory-model-number") == newModel
		if atTarget && uk {
			return next.UKPhone, nil
		}
		if !atTarget && (data("region-info") != from || data("regulatory-model-number") != oldModel) {
			return false, nil
		}
		// Preferences already match next. Keep that fact and ownership
		// together through either transition, so retrying with the previous
		// locale also restores its preferences after an interruption.
		next.UKPhone = true
		if err := writeLocaleStamp(root, next); err != nil {
			return false, err
		}
		// A registry rebuild may have restored the stock pair on this very
		// boot. Its cached UK answers still need invalidating before we forget
		// ownership. Leave the registry intact if invalidation fails.
		cache := filepath.Join(root, "private/var/containers/Shared/SystemGroup/systemgroup.com.apple.mobilegestaltcache/Library/Caches/com.apple.MobileGestalt.plist")
		if err := os.Remove(cache); err != nil && !os.IsNotExist(err) {
			return false, err
		}
		if atTarget {
			return false, nil
		}
		props.set("region-info", vData(to))
		props.set("regulatory-model-number", vData(newModel))
		return uk, writeFileAtomic(path, serializeRegistry(reg))
	}
	return false, nil
}

// mergePlist updates a dictionary plist, creating it if missing and leaving unreadable
// preferences untouched.
func mergePlist(path string, keys map[string]any) error {
	doc := map[string]any{}
	var info os.FileInfo
	var xattrs map[string][]byte
	if f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0); err == nil {
		defer f.Close()
		info, err = f.Stat()
		if err != nil {
			return err
		}
		if !info.Mode().IsRegular() {
			return fmt.Errorf("%s: not a regular file", path)
		}
		xattrs = readGuestMetaXattrs(int(f.Fd()))
		raw, err := io.ReadAll(f)
		if err != nil {
			return err
		}
		// A file this cannot read as a dictionary is left as it is: rewriting it with only
		// these keys would lose the rest of its preferences.
		if _, err := plist.Unmarshal(raw, &doc); err != nil {
			return fmt.Errorf("%s: %v", path, err)
		}
		if doc == nil {
			return fmt.Errorf("%s: not a dictionary", path)
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	for k, val := range keys {
		doc[k] = val
	}
	if info != nil {
		data, err := plist.Marshal(doc, plist.BinaryFormat)
		if err != nil {
			return err
		}
		return writeFileAtomicWithXattrs(path, data, info.Mode().Perm(), xattrs)
	}
	// For new preferences, create a unique non-symlink temp file with mode 0644 so the
	// host umask applies as writePlist does.
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return writePlistAtomicNew(path, doc)
}

func localeCmd(args []string) error {
	fl := flag.NewFlagSet("locale", flag.ExitOnError)
	root := fl.String("root", "", "the root")
	var s localeSettings
	fl.StringVar(&s.Locale, "locale", "", "ICU locale, e.g. en_US")
	langs := fl.String("languages", "", "BCP 47 languages, most wanted first, comma-separated")
	fl.StringVar(&s.Hour24, "hour24", "", "yes or no: the clock's format; empty: leave it")
	fl.StringVar(&s.Dark, "dark", "", "yes, no or auto: dark appearance, or iOS's Automatic; empty: leave it")
	fl.StringVar(&s.TextSize, "textsize", "", "UIContentSizeCategory name, e.g. UICTContentSizeCategoryXL; empty: leave it")
	fl.StringVar(&s.ReduceMotion, "reducemotion", "", "yes or no: Reduce Motion; empty: leave it")
	fl.StringVar(&s.BoldText, "boldtext", "", "yes or no: Bold Text; empty: leave it")
	fl.StringVar(&s.ReduceTransparency, "reducetransparency", "", "yes or no: Reduce Transparency; empty: leave it")
	kbs := fl.String("keyboards", "", "input modes to add to iOS's keyboards, e.g. en_US,de_DE")
	fl.Parse(args)
	if *root == "" || fl.NArg() != 0 {
		usage()
	}
	if *langs != "" {
		s.Languages = strings.Split(*langs, ",")
	}
	if *kbs != "" {
		s.Keyboards = strings.Split(*kbs, ",")
	}
	return applyLocale(*root, s)
}
