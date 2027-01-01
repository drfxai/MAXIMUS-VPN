# Maximus Manager: post-quantum Xray installs

Maximus Manager's **Xray** and **3X-UI** installs can put two post-quantum layers on the VLESS + REALITY + Vision
inbound they create:

| Option | Default | What it does | Who can still connect |
| --- | --- | --- | --- |
| **VLESS Encryption** (`mlkem768x25519plus`) | **On** | A hybrid ML-KEM-768 + X25519 key exchange inside VLESS (XTLS/Xray-core#5067, Xray v25.9.5+). The tunnel's own keys no longer depend only on REALITY's TLS 1.3 handshake. | Only clients with VLESS Encryption: the MAXIMUS Android app, Xray 25.9.5+, Mihomo 1.19.13+, current v2rayNG. Older Xray, older v2rayNG/NekoBox and every sing-box based client (including MAXIMUS for Windows) are refused. |
| **ML-DSA-65 REALITY signature** | Off | REALITY's server also signs with ML-DSA-65 (Xray v25.7.26+, XTLS/Xray-core#4915); links carry the public key as `pqv`. | Everyone. Clients that read `pqv` check the signature; others connect without that check. Adds about 2.6 KB to every link (harder to share as a QR code). |

REALITY's own handshake already uses the X25519MLKEM768 key share: Xray REALITY servers v26.9.8+ only accept a
ClientHello that carries it (XTLS/Xray-core#7259), which is why every Manager link keeps `fp=chrome`.

Marzban gets neither option (Marzban v0.8.4 writes its users' links itself, without `encryption` or `pqv`, so a
server-side key would only lock its own links out). sing-box installs get neither (sing-box implements neither).

## Where the keys come from

No post-quantum key is made on the phone.

- **Xray install** — the server config is written with two placeholders (`MM_PQ_DECRYPTION_SLOT`,
  `MM_PQ_MLDSA65_SEED_SLOT`). The installer then runs the Xray it just installed (`xray vlessenc`, `xray mldsa65`),
  checks the printed values against base64url patterns, writes the server halves into the root-owned config with
  `sed`, refuses to continue if a slot is left, and runs `xray run -test`. It reports only the client halves
  (`##RESULT VLESS_ENCRYPTION=…`, `##RESULT MLDSA65_VERIFY=…`). The X25519-authenticated VLESS Encryption pair is
  used: the key exchange is the ML-KEM-768 + X25519 hybrid either way, and the ML-KEM-768-authenticated client key
  would add 1.5 KB to every link.
- **3X-UI install** — the keys come from the panel's own Xray through its API (`getNewVlessEnc`,
  `getNewmldsa65`), exactly as 3X-UI makes REALITY keys for itself, so the links 3X-UI shows match.
- If the server was given a slot but reports no key, the install fails instead of producing a link that cannot
  connect (`MmInstallPlans.pqResults`).
- The install record keeps only the client halves (`vlessEncryption`, `mldsa65Verify`); the server halves stay on the
  server.

## VLESS Encryption without TLS: opt-in only (Xray #7508)

Upstream Xray's VLESS Encryption server reads its handshake before it applies the handshake timeout
([XTLS/Xray-core#7508](https://github.com/XTLS/Xray-core/issues/7508), fix pending in
[#7510](https://github.com/XTLS/Xray-core/pull/7510), no release has it as of v26.12.22). On a bare VLESS inbound
anyone who finds the port can hold sockets open until the server runs out of file descriptors. Both servers
Maximus Manager installs run upstream Xray: the server-tools build is Xray-core v26.12.31 (server-tools-v7; v26.11.9 before 2027-01-02), and 3X-UI v3.13.5 bundles
v26.12.22.

Maximus Manager follows the same rule as Panels (#410):

- `MmPq.needsOptIn(decryption, security)` is true for an inbound with a VLESS Encryption key and no TLS or REALITY in
  front of it, while `ThreeXUiConfigGenerator.UPSTREAM_XRAY_7508_FIXED` is false (one switch for both features).
- `MmPq.requireOptInIfNeeded` runs on the finished inbound JSON in both builders (`MmServerConfigs.xrayReality` and
  `MmServerConfigs.xuiRealityInbound`) and throws `VlessEncryptionOptInRequired` unless the caller passes the user's
  explicit opt-in. Checking the output, not the options, means a later change to a builder cannot create such an
  inbound silently.
- Maximus Manager itself only ever puts VLESS Encryption **behind REALITY**, so it never asks for the opt-in today.
  It has no "VLESS Encryption without TLS" mode; one would need its own warning and switch, as Panels has.

Why REALITY is enough: a peer that does not prove the REALITY key is handed to the target site before VLESS sees a
byte, so only holders of the link can reach the VLESS Encryption handshake. Measured on loopback with the
server-tools Xray v26.11.9 (`policy.levels.0.handshake = 2`, ten silent TCP connections, checked after 6 s):

| Inbound | Silent sockets still open |
| --- | --- |
| VLESS Encryption, no TLS | 10/10 (#7508) |
| plain VLESS, no TLS | 0/10 |
| VLESS Encryption inside REALITY | 10/10 |
| plain VLESS inside REALITY | 10/10 |

REALITY holds a silent socket open with or without VLESS Encryption (that is REALITY's own behaviour while it waits
for a ClientHello), so adding VLESS Encryption inside REALITY adds no exposure to unauthenticated peers.

When an Xray release with #7510 is bundled by both the server-tools build and 3X-UI, set
`UPSTREAM_XRAY_7508_FIXED = true`; Panels' opt-in and this guard both drop with it.

## Clients

- **Android** imports the link, keeps `encryption` and `pqv` (`ProfileExtras.MLDSA65_VERIFY`) through share-link
  round trips, and builds the Xray outbound with the user's `encryption` and REALITY's `mldsa65Verify`.
  `RuntimeCapabilities.usesVlessEncryption` lets XTLS Vision run over VLESS Encryption on any transport, as Xray
  allows (XTLS/Xray-core#5067); without VLESS Encryption the old TCP + TLS/REALITY rule stands.
- **Windows** (sing-box) refuses a VLESS Encryption link by name (`ShareLinkParser.VLESS_ENCRYPTION_UNSUPPORTED`)
  instead of dropping the key and saving a config the server refuses; the editor keeps the key and `pqv` and will not
  write `encryption=none` over them. A link with only `pqv` imports and connects without the extra check.

## Tests

- `app/src/test/java/com/example/manager/MmPostQuantumTest.kt` — options per recipe, server configs and their slots,
  installer script (order of write/fill/test, valid `sh`), finish → links and secrets, the #7508 opt-in guard, the
  app's own client config, and the fixtures for the real-Xray check.
- `core/src/test/kotlin/com/drfxai/maximus/core/PostQuantumLinkTest.kt` — the Windows link parser and editor.
- `tools/xray-pq-validation/check.py` (CI, "Checks" workflow) downloads the Xray the app installs (release
  `ServerBinaries.RELEASE_TAG`, SHA-256 pinned in `tools/server-tools/SHA256SUMS`), runs the installer's own key-fill
  script against it, starts the filled config on loopback and proves: traffic through REALITY + VLESS Encryption +
  Vision + ML-DSA-65 with the outbound the app builds from the link; a client without VLESS Encryption is refused; a
  client with a wrong ML-DSA-65 key is refused; a client without `pqv` still connects. It needs internet (REALITY
  borrows TLS from the target site).
