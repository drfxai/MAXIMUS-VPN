#!/usr/bin/env bash
# The sing-box rule-sets for "Iranian sites and IPs go direct", pinned by commit and SHA-256, into $OUT/rules
# (default desktop/resources/windows/rules):
#   geoip-ir.srs            SagerNet/sing-geoip (rule-set branch), GeoLite2-derived data, CC BY-SA 4.0
#   geosite-category-ir.srs SagerNet/sing-geosite (rule-set branch), from v2fly/domain-list-community, MIT
# Licence texts: licenses/routing/.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
dir="${RULES_OUT:-${OUT:-$root/desktop/resources/windows}/rules}"
mkdir -p "$dir"
fetch() { # url sha256 name
  for attempt in 1 2 3; do
    if curl --fail --location --silent --show-error -o "$dir/$3" "$1"; then break; fi
    sleep $((attempt * 5))
  done
  echo "$2  $dir/$3" | sha256sum --check
}
fetch https://raw.githubusercontent.com/SagerNet/sing-geoip/66c864fcfe1535549e0658569cb514dbd35756ba/geoip-ir.srs \
  c32fcd6d71efeb283f36ce255511b0327ff5b4780c2a856e530b7495d83c50a2 geoip-ir.srs
fetch https://raw.githubusercontent.com/SagerNet/sing-geosite/1ae348bfa40900bb34003b9e01c5f9d085fc0f6b/geosite-category-ir.srs \
  1466772407db3baad2ad3ecfcb9d020ff428c91cc4a57f27d1c207c4594dfb19 geosite-category-ir.srs
ls -l "$dir"
