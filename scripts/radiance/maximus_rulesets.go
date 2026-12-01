// SPDX-License-Identifier: GPL-3.0-only
// MAXIMUS VPN (Windows build): copied into Radiance's vpn package by scripts/radiance/build-windows.sh.
package vpn

import (
	"os"
	"path/filepath"

	C "github.com/sagernet/sing-box/constant"
	O "github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
)

// maximusLocalRuleSets swaps each remote rule-set for the copy the app bundles in $MAXIMUS_RULESET_DIR/<tag>.srs.
// Lantern's server config adds remote rule-sets (geoip-ir and others) downloaded "direct"; on a filtered network that
// download fails (DNS EOF) and routing breaks. A rule-set with no bundled file stays remote, as before.
func maximusLocalRuleSets(sets []O.RuleSet) []O.RuleSet {
	dir := os.Getenv("MAXIMUS_RULESET_DIR")
	if dir == "" {
		return sets
	}
	for i, rs := range sets {
		if rs.Type != C.RuleSetTypeRemote {
			continue
		}
		for _, tag := range rs.Tag {
			if tag == "" || filepath.Base(tag) != tag {
				continue
			}
			path := filepath.Join(dir, tag+".srs")
			if st, err := os.Stat(path); err != nil || !st.Mode().IsRegular() || st.Size() == 0 {
				continue
			}
			sets[i] = O.RuleSet{
				Type:         C.RuleSetTypeLocal,
				Tag:          badoption.Listable[string](rs.Tag),
				Format:       C.RuleSetFormatBinary,
				LocalOptions: O.LocalRuleSet{Path: path},
			}
			break
		}
	}
	return sets
}
