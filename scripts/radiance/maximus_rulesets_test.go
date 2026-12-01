// SPDX-License-Identifier: GPL-3.0-only
// Copied next to maximus_rulesets.go by scripts/radiance/build-windows.sh and run there before the build.
package vpn

import (
	"os"
	"path/filepath"
	"testing"

	C "github.com/sagernet/sing-box/constant"
	O "github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
)

func remoteRuleSet(tag string) O.RuleSet {
	return O.RuleSet{
		Type:          C.RuleSetTypeRemote,
		Tag:           badoption.Listable[string]{tag},
		Format:        C.RuleSetFormatBinary,
		RemoteOptions: O.RemoteRuleSet{URL: "https://example.invalid/" + tag + ".srs", DownloadDetour: "direct"},
	}
}

func TestMaximusLocalRuleSets(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "geoip-ir.srs"), []byte("SRS"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "empty.srs"), nil, 0o644); err != nil {
		t.Fatal(err)
	}
	in := func() []O.RuleSet {
		return []O.RuleSet{remoteRuleSet("geoip-ir"), remoteRuleSet("geosite-unknown"), remoteRuleSet("empty"), remoteRuleSet("../geoip-ir")}
	}

	t.Setenv("MAXIMUS_RULESET_DIR", "")
	for _, rs := range maximusLocalRuleSets(in()) {
		if rs.Type != C.RuleSetTypeRemote {
			t.Fatalf("without MAXIMUS_RULESET_DIR every rule-set stays remote, got %v", rs.Type)
		}
	}

	t.Setenv("MAXIMUS_RULESET_DIR", dir)
	out := maximusLocalRuleSets(in())
	if out[0].Type != C.RuleSetTypeLocal || out[0].LocalOptions.Path != filepath.Join(dir, "geoip-ir.srs") ||
		out[0].Format != C.RuleSetFormatBinary || out[0].RemoteOptions.URL != "" || len(out[0].Tag) != 1 || out[0].Tag[0] != "geoip-ir" {
		t.Fatalf("geoip-ir should use the bundled file: %+v", out[0])
	}
	for i, why := range map[int]string{1: "no bundled file", 2: "empty bundled file", 3: "tag is a path"} {
		if out[i].Type != C.RuleSetTypeRemote || out[i].RemoteOptions.URL == "" {
			t.Fatalf("rule-set %d (%s) should stay remote: %+v", i, why, out[i])
		}
	}
}
