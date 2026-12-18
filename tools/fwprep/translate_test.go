// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestEnableOnDeviceTranslate(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "private/var/preferences/FeatureFlags/Domain/Translate.plist")

	// No overrides yet: both GeneralASR flags are disabled.
	if err := enableOnDeviceTranslate(root); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{
		"asset_services_general_asr": map[string]any{"Enabled": false},
		"asset_services_ngasr":       map[string]any{"Enabled": false},
	}
	got := readDict(t, path)
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("Translate.plist = %#v, want %#v", got, want)
	}

	// Second call is idempotent and does not rewrite the file.
	stBefore, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := enableOnDeviceTranslate(root); err != nil {
		t.Fatal(err)
	}
	stAfter, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if !stAfter.ModTime().Equal(stBefore.ModTime()) {
		t.Fatal("Translate.plist was rewritten unnecessarily")
	}

	// Unrelated keys and nested fields are preserved while re-enforcing Enabled=false.
	seeded := map[string]any{
		"OtherFlag":                  map[string]any{"Enabled": true},
		"asset_services_general_asr": map[string]any{"Enabled": true, "Extra": "keep"},
	}
	raw, err := plist.Marshal(seeded, plist.XMLFormat)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, raw, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := enableOnDeviceTranslate(root); err != nil {
		t.Fatal(err)
	}
	wantMerged := map[string]any{
		"OtherFlag":                  map[string]any{"Enabled": true},
		"asset_services_general_asr": map[string]any{"Enabled": false, "Extra": "keep"},
		"asset_services_ngasr":       map[string]any{"Enabled": false},
	}
	if got := readDict(t, path); !reflect.DeepEqual(got, wantMerged) {
		t.Fatalf("merged Translate.plist = %#v, want %#v", got, wantMerged)
	}

	// A damaged plist returns an error instead of being silently overwritten.
	if err := os.WriteFile(path, []byte("not a plist"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := enableOnDeviceTranslate(root); err == nil {
		t.Fatal("damaged Translate.plist was overwritten")
	}
}
