# MAXIMUS VPN — on-device AI agent ("دستیار هوشمند" / "ИИ-агент")

Branch `feat/ai-agent`, stacked on `feat/autopilot-v2` (#469) → `fix/463-quality-failover` (#468). English code; UI in
English / Persian / Russian. Package `com.example.vpn.agent`.

## 1. What it is

A self-improving, self-healing agent that spans the connection side of the app. It **remembers every connection forever**,
**learns** which path works on which network at which time, **repairs** broken states, **tunes** its own parameters inside
hard bounds and **upgrades its own policy** when its journal shows a better one. It acts through the app's existing machinery
(Autopilot ranking, failover / hot swap, subscription refresh, settings) instead of a second implementation.

## 2. Design decisions

| Decision | Why |
|---|---|
| **Fully on-device, no cloud LLM.** | When the VPN is down there is no internet; an agent that needs a server is useless exactly when it is needed. Also no user data leaves the phone. |
| **Contextual bandit**, not a language model. | The decision is "which path (and settings) first, here, now": a classic explore/exploit problem with a measurable reward. Thompson sampling + LinUCB are small, fast, explainable and testable. |
| **Rule-based healer** with cool-downs. | Broken states (dead configs, stuck core, stale subscriptions, impossible settings) have known signatures; rules are predictable and safe. Learning decides *order*, rules decide *repairs*. |
| **Self-tuning inside hard bounds.** | Parameters move one step at a time and are always clamped; the safety rules of #463/#468 are not tunable. |
| **Append-only journal, never deleted.** | Owner's rule. Raw events are the ground truth; every derived table can be rebuilt from them. |
| **Integrate, don't duplicate.** | `NetworkProfileBook`, `AutopilotScore`, `NetworkConditions`, `WarmStandby`, `MakeBeforeBreak` / hot swap, `EchDoh`, `SubscriptionManager` are reused; the agent observes and advises. |

## 3. Architecture

```
NetworkProfileBook.observer ─┐            (every success / failure / death / throughput / upload)
Autopilot network check ─────┼─► AiAgent (one background thread) ─► AgentBrain ─► JournalStore (SQLite, append-only)
autopilotSwitch (hot swap) ──┘                                         │   └► JournalArchiver (gzip segments, never deleted)
                                                                        ├─ AgentPolicy (Thompson + LinUCB)
RayVpnService.autopilotBonus ◄── AiAgent.advice (±15 pts) ◄────────────┤
firstWave width ◄── AiAgent.raceWidth;  AutopilotLoop ◄── standbyRefreshMs ◄─ ParameterTuner
1-min tick: AppAgentHost.snapshot + journal ─► SelfHealer ─► AppAgentHost.run (subscription refresh, settings repair,
                                                                 existing stall failover) ─► HEAL events
10-min tick: tune, PolicyUpgrader (offline replay), archive when > 200 MB
Settings → Connection → Failover → "On-device AI agent" sheet (status, best path per network, last heals, export / import)
```

### 3.1 Experience journal (`AgentEvent`, `JournalStore`, `SqliteJournalStore`)
One row per event: `CONNECT_ATTEMPT/RESULT`, `DEATH`, `THROUGHPUT`, `UPLOAD`, `PROBE` (UDP, Cloudflare, SNI filter, DNS tamper,
international k/n, DoH per resolver, RTTs, MTU), `FINGERPRINT` (transport, time bucket, feature vector), `SWITCH`, `SETTING`
(clean IP, Cloudflare front, DoH, fragment / SNI / MTU / mux), `HEAL`, `TUNE`, `POLICY`, `SUBSCRIPTION`, `ACTION`, `NOTE`.
Outcome rows carry the arm (path kind + settings), the config's one-way fingerprint, latency, throughput, failure reason, the
reward and the context vector at that moment, so the policy can be replayed exactly. No address, UUID, password or SSID is stored
(networks are `cell:<MCCMNC>` or the salted Wi-Fi hash from `NetworkIdentity`).

Own SQLite file `maximus_agent.db` (WAL), separate from Room's `maximus_vpn.db` — which uses `fallbackToDestructiveMigration` —
so no Room migration can ever wipe the agent's memory. `onUpgrade` is additive only.

### 3.2 Storage behaviour ("never delete")
- Raw rows are **never deleted and never updated**. `append` is idempotent by a random 128-bit uid.
- Derived tables (per network × arm statistics, posteriors, tunables) are **compaction**: small, rebuilt from the raw rows at any
  time (`rebuildAggregates`, also a healer action), raw rows kept.
- When the hot store passes **200 MB** (`JournalArchiver.DEFAULT_CAP_BYTES`), the oldest rows are written to
  `noBackupFilesDir/agent/archive/segment-<firstSeq>-<lastSeq>.jsonl.gz`, fsynced, **read back and verified** (row count + CRC32);
  only then does the store move them out, and the store itself re-reads the rows and checks the same CRC inside a transaction
  before removing anything (`moveToArchive`); moved uids are kept in an `archived` table so they stay "known". Every event ever
  appended stays readable: hot store ∪ segments == everything (tested byte for byte). Segment files are never deleted or
  rewritten; a crashed run's segment is reused only if identical, otherwise a new one is written beside it. Runs down to 150 MB
  (75 % of cap). Typical size: ~400 B/event → ~500 k events before the first archive.
- **Backup**: Export writes one zip (`manifest.json`, `state.json`, `journal.jsonl`, `archive/*`) to a file the user picks.
  Import only appends unknown events (by uid) and rebuilds the derived tables; importing twice changes nothing.
- **Optional sharing (design only, off, not built)**: a future opt-in could upload *anonymised aggregates* (arm × severity ×
  transport success rates, no network keys, no fingerprints) to the user's **own** server, signed with a device key, so that
  several phones of one owner learn together. `AiAgent.SHARE_LEARNINGS_DEFAULT = false`; no code path uploads anything.

### 3.3 Policy (`AgentPolicy`)
- **Arms** (`AgentArm`): `PathKind` × transport × fragment × mux × fake-SNI pool, e.g. `ech-cdn/xhttp+frag`. Every arm backs off
  to its kind (`ech-cdn`) when it has no evidence of its own.
- **Context** (`AgentContext`, 14 features): bias, cellular/Wi-Fi, UDP blocked, Cloudflare up, SNI filtered, DNS poisoned,
  whitelist, international success ratio, throttled, DoH fraction, time of day (sin/cos), international RTT; plus the network key
  and a 4-hour bucket.
- **Thompson sampling** per (network, arm) on a discounted Beta posterior (half-life 3 days by default, a death weighs 2).
- **LinUCB** per arm over the context features (Sherman–Morrison updates): what Irancell taught transfers to a new carrier or Wi-Fi
  with the same fingerprint.
- Estimate = Beta(1 + k·linear + own + ½·kind); ranking value = mean + exploration × (sample − mean); points =
  (value − 0.5) × 2 × 15, clamped to ±15, added as `AutopilotScore.Parts.agent` **inside** the Autopilot's own −60…+40 clamp, so
  the last good path (+100) is never overruled. No positive points into an arm the measured conditions speak against until it
  has ≥ 3 own outcomes here. Quarantined configs get −15.
- **Reward** (`AgentReward`): failure / death 0; success 0.6 + up to 0.4 for throughput on a log scale from the **50 KB/s floor**
  to 2 MB/s; a success under the floor 0.2; slow time-to-traffic costs up to 0.15. Throughput and upload samples count half.

### 3.4 Self-healing (`SelfHealer`, `AppAgentHost`)
| Broken state | Signature | Repair |
|---|---|---|
| Dead config | ≥ 6 failures in a row on ≥ 2 networks, no success for 3 days | soft quarantine 24 h (advice −15); the config is **not** deleted; a success lifts it; **never the pinned pick** |
| Stuck core | connected, download frozen while upload grows for ≥ 60 s; or "tunnel up, nothing passes" ≥ 120 s; watchdog not already on it | existing stall failover `VpnController.tryAnotherServer` (make-before-break, #468 rules, never in a pinned session) |
| Bad DNS | DoH in use silent, another answers | `EchDoh` already swaps at core build; journalled |
| Stale subscriptions | last good refresh > 24 h, or ≥ 3 failing | `SubscriptionManager.refreshDue()` (its own back-off applies) |
| Corrupted settings | MTU ∉ 1280–1500, DNS not a URL/address, thresholds/ports out of range | reset only that key to its default (`SettingsDoctor`); never the user's choices (pinned config, Autopilot/failover switches, routing, theme) |
| CDN failing, clean IPs old | ≥ 3 CDN failures this hour, last scan > 7 days | advised (clean-IP scan runs inside the connect flow; not an action yet) |
| Everything failing here | ≥ 3 kinds failed in 10 min, no success | prefer relay / reverse / engines / DNS tunnel for 10 min |
| Derived tables inconsistent | — | rebuild from the journal |

Every action has a cool-down (5 min … 24 h) and there are at most 6 actions per hour. Every repair is journalled (`HEAL`,
`ACTION`) and shown in the sheet.

### 3.5 Self-tuning (`ParameterTuner`) and self-upgrade (`PolicyUpgrader`)
- **Race width** at Connect: 3 (< 30 % failures here) … 5 (≥ 60 %), within `ConnectBudget.MIN/MAX_RACE_WIDTH`.
- **Warm-standby re-proof**: 30 s (≥ 1 mid-session death / h) … 90 s (no deaths in a day, ≥ 5 good sessions), bounds 30–120 s.
- One step per tune; always clamped; changes journalled.
- **Not tunable**: 50 KB/s floor, < 15 s failover target, #468 strike rules / grace, `WarmStandby.DIRECT_SWITCH_MS`, pinned pick.
- **Self-upgrade**: every 100 outcomes or 6 h, replay the last ≤ 1 500 outcomes offline through 6 candidate parameter sets
  (half-life ×½/×2, prior strength ×½/×2, combos); adopt only if the Brier score improves ≥ 2 %; exploration fades with evidence
  (0.5/√(1+n/50), 0.1–0.5). After an upgrade, 40 live outcomes are watched; worse than promised by > 10 % → automatic rollback.
  Every version change is a `POLICY` event (history never deleted).

### 3.6 Capabilities as actions (`AgentCapability`)
Clean-IP scanner, Cloudflare/CDN fronts incl. the ECH front `cdn.drfxai.top`, XHTTP split, the registered Iran relay and foreign
servers, Maximus tunnel and reverse tunnel, DNSTT, config-free engines (Psiphon / WARP), fragment / mux / MTU, subscription
refresh, DoH switch, core restart, settings repair. Path capabilities are exercised through the ranking (the agent's arms are
exactly these kinds × settings; Smart Connect and the Autopilot own the connect); repairs through `AppAgentHost`. A capability a
build/session lacks is logged as "advised" instead of done.

### 3.7 Relay health (server autopilot, PR #470)
`scripts/tunnel-autopilot` keeps per-path scores on the Iran relay (`maximus-autopilot`) but exposes no endpoint the app can read
today. Design: publish a small signed JSON (`/.well-known/maximus/relay-health.json`: per carrier liveness, bulk score, current
path, last switch) behind the relay's TLS front, or a `#relay-health=` fragment in the subscription; the app would journal it as a
`PROBE` and add it as context features for the `relay` arms. Not built.

## 4. Safety rules kept
Pinned / manual pick unchanged (advice applies only to Smart Connect / Autopilot ranking; quarantine never touches the pinned
config; the stall failover it uses never acts in a pinned session). 50 KB/s floor, failover < 15 s, no silent release,
domain-only / TLS paths: all from #463/#468/#469, untouched. The agent's whole effect on ranking is bounded (±15 inside −60…+40).
Agent failures never break a connect: every hook is `runCatching`, the agent runs on its own thread, and it starts after the app.

## 5. Tests
`AgentPolicyTest` (Beta sampling, learning per network, transfer to a new network, bounds fuzz, no exploring into ruled-out arms,
quarantine, death weight, half-life, reward floor, state reload), `AgentJournalTest` (idempotent append, JSON round trip, archive
keeps every event byte-for-byte, segments never deleted across runs, receipt checks, crash-safe segments, backup round trip with
dedupe, source guard: no DROP / UPDATE / destructive migration / segment deletion, single receipt-guarded removal),
`AgentHealerTunerTest` (every healer rule, pinned never quarantined, cool-downs and hourly cap, settings doctor, brain + host,
tuner bounds fuzz, one-step moves, fixed rules not tunable, upgrader adopt + rollback, derived tables rebuilt from the journal),
`SqliteJournalStoreTest` (Robolectric: real SQLite append / idempotency / archive / receipt refusal).

## 6. Not done / next
- Device test on Mokhaberat / Irancell (none yet).
- Clean-IP scan as a direct healer action (today: advised).
- Relay health from the server autopilot (design above).
- Settings-level arms beyond what the profile carries (global fragment / MTU experiments as explicit exploration).
- Opt-in anonymised sharing (design above; off).
