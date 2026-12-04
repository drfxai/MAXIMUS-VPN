#!/usr/bin/env bash
# The pinned official Tor Expert Bundle for the simulator's Tor rows (linux-x86_64).
set -euo pipefail
exec bash "$(dirname "$0")/../engines/tor-expert-bundle.sh" linux-x86_64 "${1:?out dir}"
