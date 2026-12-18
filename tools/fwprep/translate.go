// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"

	"github.com/blacktop/go-plist"
)

// Translate's firmware feature flags enable asset_services_general_asr by default,
// requiring Cryptex1 ASR bundles (com.apple.MobileAsset.UAF.Speech.AutomaticSpeechRecognition)
// whose personalization against Apple's TSS fails without Apple hardware (HTTP 403).
// Without a complete ASR pair, translationd marks every locale pair incomplete and falls
// back to Apple's online Osprey servers, which require FairPlay Mescal SEP attestation
// (-42184). Disabling asset_services_general_asr and asset_services_ngasr lets translationd
// use the plain-file on-device ASR and MT models inside UAF_Translation_Assets.
var translateDisabledFlags = []string{
	"asset_services_general_asr",
	"asset_services_ngasr",
}

func enableOnDeviceTranslate(root string) error {
	path := filepath.Join(root, "private/var/preferences/FeatureFlags/Domain/Translate.plist")
	flags := map[string]any{}
	raw, err := os.ReadFile(path)
	if err == nil {
		if _, err := plist.Unmarshal(raw, &flags); err != nil {
			return err
		}
	} else if !os.IsNotExist(err) {
		return err
	}
	changed := false
	for _, key := range translateDisabledFlags {
		entry, _ := flags[key].(map[string]any)
		if entry == nil {
			entry = map[string]any{}
		}
		if entry["Enabled"] == false {
			continue
		}
		entry["Enabled"] = false
		flags[key] = entry
		changed = true
	}
	if !changed {
		return nil
	}
	data, err := plist.Marshal(flags, plist.XMLFormat)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return writeFileAtomic(path, data)
}
