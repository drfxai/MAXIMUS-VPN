# Third party notices

The Android application bundles the official XTLS/libXray release `v26.12.31` and Xray-core. The project is distributed under the MIT License and Mozilla Public License 2.0, reproduced below.

- libXray source: https://github.com/XTLS/libXray
- Xray-core source: https://github.com/XTLS/Xray-core
- Pinned Android artifact: `libxray-android.zip` from the libXray `v26.12.31` release. CI verifies SHA-256 `df683072476742bb16b1849dac2134f37ac4ace97fa4d53d18c60577f086bc0d` before extracting the AAR.
- The AAR is downloaded during CI and is not stored in this repository.
- Mihomo (MetaCubeX) `v1.19.36`, GNU General Public License v3.0. It runs as a separate program
  (`libmihomo.so`, an executable), started by the app and reached only over a local SOCKS port; it is
  not linked into the app. The exact source it is built from is
  https://github.com/MetaCubeX/mihomo/tree/v1.19.36 (Go module `github.com/metacubex/mihomo@v1.19.36`,
  checksum `h1:+nkzw4xRehvk2ldLHMelXszd0ES1ysE/ArL92KPfQno=`), built by `scripts/engines/mihomo.sh`.
  You may obtain, modify and redistribute that program under the GPL-3.0; the full license text is at
  https://www.gnu.org/licenses/gpl-3.0.txt. On request, the corresponding source for any release is
  provided by the MAXIMUS VPN maintainer.
- Psiphon tunnel-core, commit `515c9365b86dda204e0759e870f2ba6690e043f4` (Go module
  `github.com/Psiphon-Labs/psiphon-tunnel-core@v0.0.14-beta-ios.0.20261216201441-515c9365b86d`,
  checksum `h1:SdA12cShJQ/Gk9+/xCKcgtBX/GfgjRd96K9WjLpKyAM=`), GNU General Public License v3.0. Like
  Mihomo it runs as a separate program (`libpsiphon.so`) reached over a local SOCKS port; its source is
  https://github.com/Psiphon-Labs/psiphon-tunnel-core/tree/515c9365b86dda204e0759e870f2ba6690e043f4 and
  it is built by `scripts/engines/psiphon.sh`. The same source offer as for Mihomo applies. Psiphon's
  network settings are issued by Psiphon Inc. and are not part of this repository.
- Shir o Khorshid tunnel-core (شیر و خورشید, the community Psiphon fork for Iran), commit
  `8d6342ec68dd6d6926939347d3372a28874a15c4` of https://github.com/shirokhorshid/psiphon-tunnel-core (branch
  `shirokhorshid`, which merges Psiphon tunnel-core `4d6eb0e8`), GNU General Public License v3.0. It runs as a
  separate program (`libshirokhorshid.so`) reached over a local SOCKS port, built by
  `scripts/engines/shirokhorshid.sh` from the repository's own `vendor/` directory with one MAXIMUS change to
  ConsoleClient (`scripts/engines/psiphon-link-dns.py`: use the phone's link DNS servers). The complete corresponding
  source, including that change, is published with every release as `Shirokhorshid-source.tar.gz` (from the release
  after V1.0.6 on its companion release `engines-<tag>`; see docs/DOWNLOADABLE_ENGINES.md, "Release layout"). The fork's Android
  app (https://github.com/shirokhorshid/shirokhorshid-android, GPL-3.0, read at `2c719306c2340938cbafcb3dc59c8e03173bcf8c`,
  and its open pull request #73 at `39c3d51f1fb89581628939b618964aba8874b522`) was read for how it configures the core
  (protocol selection, Conduit filtering, CDN fronting); no code, names of its private build values, server entries,
  icons or other branding assets are copied. Shir o Khorshid is not developed or endorsed by Psiphon Inc.
- dnstt `v1.20260501.0` (David Fifield), CC0 1.0 Universal (public domain). Runs as a separate program
  (`libdnstt.so`); source https://www.bamsoftware.com/git/dnstt.git, built by `scripts/engines/dnstt.sh` with
  `scripts/engines/dnstt-query-rate.patch` (a query rate cap), `scripts/engines/dnstt-multipath.patch` (several
  resolvers, backup domains), `scripts/engines/dnstt-timing-jitter.patch` and `scripts/engines/dnstt-alphabet.patch`
  (query names in a custom alphabet instead of base32) and `scripts/engines/dnstt-session-watch.patch` (exit when the
  session dies, resolver order) applied. The Install Center's dnstt-server adds
  `scripts/server-tools/dnstt-server-domains.patch` and `scripts/server-tools/dnstt-server-alphabet.patch`. The patches
  are this project's own work (AGPL-3.0-only; the upstream code stays CC0).
- usque `v4.2.1` (Diniboy1123, commit `6aa03fc97d12848dce34eedbd187fb1077b5d1ea`), MIT License. A Cloudflare WARP client over MASQUE
  (WireGuard inside HTTP/3). Runs as a separate program (`libusque.so`) reached over a local SOCKS port;
  source https://github.com/Diniboy1123/usque/tree/v4.2.1, built by `scripts/engines/usque.sh` with one MAXIMUS patch
  (`scripts/engines/usque-pq.py`: post-quantum hybrid key exchange X25519MLKEM768 first, X25519 fallback, and a report of
  the negotiated group; plus a backport of upstream commit `fe515ae4d64d` from v5.0.0, so the endpoint key pin fails
  closed when the endpoint sends no certificate).
- Tor, from the Guardian Project's tor-android `0.4.9.6` (AAR sha256 `45dfecd0ef3acd82bbab41ff733db3e3853e5fe417266cb578d2d46e2274a0bc`) (`info.guardianproject:tor-android`, with
  `jtorctl 0.4.5.7`), BSD 3-Clause License; source https://github.com/guardianproject/tor-android and
  https://gitlab.torproject.org/tpo/core/tor.
- lyrebird (The Tor Project), tag 0.10.2, commit `0b5d00a0abb2` (Go module
  `gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird@v0.0.0-20261217175654-0b5d00a0abb2`,
  checksum `h1:LQ0pTVc/fiew9r4Q4QQ/VJFp3ltScfU9Nw30ZijAluE=`), BSD 3-Clause License, with parts under the
  GNU General Public License v3.0 (see its LICENSE-GPL3.txt). Runs as a separate program
  (`liblyrebird.so`) started by Tor; built by `scripts/engines/lyrebird.sh`. Its built-in Snowflake bridge
  lines come from Snowflake v2.11.0. The same source offer as for Mihomo applies.
- QR codes: ZXing core (https://github.com/zxing/zxing), Apache License 2.0. Camera: AndroidX CameraX, Apache License 2.0.
- Background upkeep: AndroidX WorkManager and App Startup (https://developer.android.com/jetpack/androidx), Apache License 2.0.

## MIT License (libXray)

MIT License

Copyright (c) 2023-2025 XTLS

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.


## Mozilla Public License 2.0 (Xray-core)

Mozilla Public License Version 2.0
==================================

1. Definitions
--------------

1.1. "Contributor"
    means each individual or legal entity that creates, contributes to
    the creation of, or owns Covered Software.

1.2. "Contributor Version"
    means the combination of the Contributions of others (if any) used
    by a Contributor and that particular Contributor's Contribution.

1.3. "Contribution"
    means Covered Software of a particular Contributor.

1.4. "Covered Software"
    means Source Code Form to which the initial Contributor has attached
    the notice in Exhibit A, the Executable Form of such Source Code
    Form, and Modifications of such Source Code Form, in each case
    including portions thereof.

1.5. "Incompatible With Secondary Licenses"
    means

    (a) that the initial Contributor has attached the notice described
        in Exhibit B to the Covered Software; or

    (b) that the Covered Software was made available under the terms of
        version 1.1 or earlier of the License, but not also under the
        terms of a Secondary License.

1.6. "Executable Form"
    means any form of the work other than Source Code Form.

1.7. "Larger Work"
    means a work that combines Covered Software with other material, in
    a separate file or files, that is not Covered Software.

1.8. "License"
    means this document.

1.9. "Licensable"
    means having the right to grant, to the maximum extent possible,
    whether at the time of the initial grant or subsequently, any and
    all of the rights conveyed by this License.

1.10. "Modifications"
    means any of the following:

    (a) any file in Source Code Form that results from an addition to,
        deletion from, or modification of the contents of Covered
        Software; or

    (b) any new file in Source Code Form that contains any Covered
        Software.

1.11. "Patent Claims" of a Contributor
    means any patent claim(s), including without limitation, method,
    process, and apparatus claims, in any patent Licensable by such
    Contributor that would be infringed, but for the grant of the
    License, by the making, using, selling, offering for sale, having
    made, import, or transfer of either its Contributions or its
    Contributor Version.

1.12. "Secondary License"
    means either the GNU General Public License, Version 2.0, the GNU
    Lesser General Public License, Version 2.1, the GNU Affero General
    Public License, Version 3.0, or any later versions of those
    licenses.

1.13. "Source Code Form"
    means the form of the work preferred for making modifications.

1.14. "You" (or "Your")
    means an individual or a legal entity exercising rights under this
    License. For legal entities, "You" includes any entity that
    controls, is controlled by, or is under common control with You. For
    purposes of this definition, "control" means (a) the power, direct
    or indirect, to cause the direction or management of such entity,
    whether by contract or otherwise, or (b) ownership of more than
    fifty percent (50%) of the outstanding shares or beneficial
    ownership of such entity.

2. License Grants and Conditions
--------------------------------

2.1. Grants

Each Contributor hereby grants You a world-wide, royalty-free,
non-exclusive license:

(a) under intellectual property rights (other than patent or trademark)
    Licensable by such Contributor to use, reproduce, make available,
    modify, display, perform, distribute, and otherwise exploit its
    Contributions, either on an unmodified basis, with Modifications, or
    as part of a Larger Work; and

(b) under Patent Claims of such Contributor to make, use, sell, offer
    for sale, have made, import, and otherwise transfer either its
    Contributions or its Contributor Version.

2.2. Effective Date

The licenses granted in Section 2.1 with respect to any Contribution
become effective for each Contribution on the date the Contributor first
distributes such Contribution.

2.3. Limitations on Grant Scope

The licenses granted in this Section 2 are the only rights granted under
this License. No additional rights or licenses will be implied from the
distribution or licensing of Covered Software under this License.
Notwithstanding Section 2.1(b) above, no patent license is granted by a
Contributor:

(a) for any code that a Contributor has removed from Covered Software;
    or

(b) for infringements caused by: (i) Your and any other third party's
    modifications of Covered Software, or (ii) the combination of its
    Contributions with other software (except as part of its Contributor
    Version); or

(c) under Patent Claims infringed by Covered Software in the absence of
    its Contributions.

This License does not grant any rights in the trademarks, service marks,
or logos of any Contributor (except as may be necessary to comply with
the notice requirements in Section 3.4).

2.4. Subsequent Licenses

No Contributor makes additional grants as a result of Your choice to
distribute the Covered Software under a subsequent version of this
License (see Section 10.2) or under the terms of a Secondary License (if
permitted under the terms of Section 3.3).

2.5. Representation

Each Contributor represents that the Contributor believes its
Contributions are its original creation(s) or it has sufficient rights
to grant the rights to its Contributions conveyed by this License.

2.6. Fair Use

This License is not intended to limit any rights You have under
applicable copyright doctrines of fair use, fair dealing, or other
equivalents.

2.7. Conditions

Sections 3.1, 3.2, 3.3, and 3.4 are conditions of the licenses granted
in Section 2.1.

3. Responsibilities
-------------------

3.1. Distribution of Source Form

All distribution of Covered Software in Source Code Form, including any
Modifications that You create or to which You contribute, must be under
the terms of this License. You must inform recipients that the Source
Code Form of the Covered Software is governed by the terms of this
License, and how they can obtain a copy of this License. You may not
attempt to alter or restrict the recipients' rights in the Source Code
Form.

3.2. Distribution of Executable Form

If You distribute Covered Software in Executable Form then:

(a) such Covered Software must also be made available in Source Code
    Form, as described in Section 3.1, and You must inform recipients of
    the Executable Form how they can obtain a copy of such Source Code
    Form by reasonable means in a timely manner, at a charge no more
    than the cost of distribution to the recipient; and

(b) You may distribute such Executable Form under the terms of this
    License, or sublicense it under different terms, provided that the
    license for the Executable Form does not attempt to limit or alter
    the recipients' rights in the Source Code Form under this License.

3.3. Distribution of a Larger Work

You may create and distribute a Larger Work under terms of Your choice,
provided that You also comply with the requirements of this License for
the Covered Software. If the Larger Work is a combination of Covered
Software with a work governed by one or more Secondary Licenses, and the
Covered Software is not Incompatible With Secondary Licenses, this
License permits You to additionally distribute such Covered Software
under the terms of such Secondary License(s), so that the recipient of
the Larger Work may, at their option, further distribute the Covered
Software under the terms of either this License or such Secondary
License(s).

3.4. Notices

You may not remove or alter the substance of any license notices
(including copyright notices, patent notices, disclaimers of warranty,
or limitations of liability) contained within the Source Code Form of
the Covered Software, except that You may alter any license notices to
the extent required to remedy known factual inaccuracies.

3.5. Application of Additional Terms

You may choose to offer, and to charge a fee for, warranty, support,
indemnity or liability obligations to one or more recipients of Covered
Software. However, You may do so only on Your own behalf, and not on
behalf of any Contributor. You must make it absolutely clear that any
such warranty, support, indemnity, or liability obligation is offered by
You alone, and You hereby agree to indemnify every Contributor for any
liability incurred by such Contributor as a result of warranty, support,
indemnity or liability terms You offer. You may include additional
disclaimers of warranty and limitations of liability specific to any
jurisdiction.

4. Inability to Comply Due to Statute or Regulation
---------------------------------------------------

If it is impossible for You to comply with any of the terms of this
License with respect to some or all of the Covered Software due to
statute, judicial order, or regulation then You must: (a) comply with
the terms of this License to the maximum extent possible; and (b)
describe the limitations and the code they affect. Such description must
be placed in a text file included with all distributions of the Covered
Software under this License. Except to the extent prohibited by statute
or regulation, such description must be sufficiently detailed for a
recipient of ordinary skill to be able to understand it.

5. Termination
--------------

5.1. The rights granted under this License will terminate automatically
if You fail to comply with any of its terms. However, if You become
compliant, then the rights granted under this License from a particular
Contributor are reinstated (a) provisionally, unless and until such
Contributor explicitly and finally terminates Your grants, and (b) on an
ongoing basis, if such Contributor fails to notify You of the
non-compliance by some reasonable means prior to 60 days after You have
come back into compliance. Moreover, Your grants from a particular
Contributor are reinstated on an ongoing basis if such Contributor
notifies You of the non-compliance by some reasonable means, this is the
first time You have received notice of non-compliance with this License
from such Contributor, and You become compliant prior to 30 days after
Your receipt of the notice.

5.2. If You initiate litigation against any entity by asserting a patent
infringement claim (excluding declaratory judgment actions,
counter-claims, and cross-claims) alleging that a Contributor Version
directly or indirectly infringes any patent, then the rights granted to
You by any and all Contributors for the Covered Software under Section
2.1 of this License shall terminate.

5.3. In the event of termination under Sections 5.1 or 5.2 above, all
end user license agreements (excluding distributors and resellers) which
have been validly granted by You or Your distributors under this License
prior to termination shall survive termination.

************************************************************************
*                                                                      *
*  6. Disclaimer of Warranty                                           *
*  -------------------------                                           *
*                                                                      *
*  Covered Software is provided under this License on an "as is"       *
*  basis, without warranty of any kind, either expressed, implied, or  *
*  statutory, including, without limitation, warranties that the       *
*  Covered Software is free of defects, merchantable, fit for a        *
*  particular purpose or non-infringing. The entire risk as to the     *
*  quality and performance of the Covered Software is with You.        *
*  Should any Covered Software prove defective in any respect, You     *
*  (not any Contributor) assume the cost of any necessary servicing,   *
*  repair, or correction. This disclaimer of warranty constitutes an   *
*  essential part of this License. No use of any Covered Software is   *
*  authorized under this License except under this disclaimer.         *
*                                                                      *
************************************************************************

************************************************************************
*                                                                      *
*  7. Limitation of Liability                                          *
*  --------------------------                                          *
*                                                                      *
*  Under no circumstances and under no legal theory, whether tort      *
*  (including negligence), contract, or otherwise, shall any           *
*  Contributor, or anyone who distributes Covered Software as          *
*  permitted above, be liable to You for any direct, indirect,         *
*  special, incidental, or consequential damages of any character      *
*  including, without limitation, damages for lost profits, loss of    *
*  goodwill, work stoppage, computer failure or malfunction, or any    *
*  and all other commercial damages or losses, even if such party      *
*  shall have been informed of the possibility of such damages. This   *
*  limitation of liability shall not apply to liability for death or   *
*  personal injury resulting from such party's negligence to the       *
*  extent applicable law prohibits such limitation. Some               *
*  jurisdictions do not allow the exclusion or limitation of           *
*  incidental or consequential damages, so this exclusion and          *
*  limitation may not apply to You.                                    *
*                                                                      *
************************************************************************

8. Litigation
-------------

Any litigation relating to this License may be brought only in the
courts of a jurisdiction where the defendant maintains its principal
place of business and such litigation shall be governed by laws of that
jurisdiction, without reference to its conflict-of-law provisions.
Nothing in this Section shall prevent a party's ability to bring
cross-claims or counter-claims.

9. Miscellaneous
----------------

This License represents the complete agreement concerning the subject
matter hereof. If any provision of this License is held to be
unenforceable, such provision shall be reformed only to the extent
necessary to make it enforceable. Any law or regulation which provides
that the language of a contract shall be construed against the drafter
shall not be used to construe this License against a Contributor.

10. Versions of the License
---------------------------

10.1. New Versions

Mozilla Foundation is the license steward. Except as provided in Section
10.3, no one other than the license steward has the right to modify or
publish new versions of this License. Each version will be given a
distinguishing version number.

10.2. Effect of New Versions

You may distribute the Covered Software under the terms of the version
of the License under which You originally received the Covered Software,
or under the terms of any subsequent version published by the license
steward.

10.3. Modified Versions

If you create software not governed by this License, and you want to
create a new license for such software, you may create and use a
modified version of this License if you rename the license and remove
any references to the name of the license steward (except to note that
such modified license differs from this License).

10.4. Distributing Source Code Form that is Incompatible With Secondary
Licenses

If You choose to distribute Source Code Form that is Incompatible With
Secondary Licenses under the terms of this version of the License, the
notice described in Exhibit B of this License must be attached.

Exhibit A - Source Code Form License Notice
-------------------------------------------

  This Source Code Form is subject to the terms of the Mozilla Public
  License, v. 2.0. If a copy of the MPL was not distributed with this
  file, You can obtain one at http://mozilla.org/MPL/2.0/.

If it is not possible or desirable to put the notice in a particular
file, then You may include the notice in a location (such as a LICENSE
file in a relevant directory) where a recipient would be likely to look
for such a notice.

You may add additional accurate notices of copyright ownership.

Exhibit B - "Incompatible With Secondary Licenses" Notice
---------------------------------------------------------

  This Source Code Form is "Incompatible With Secondary Licenses", as
  defined by the Mozilla Public License, v. 2.0.


## Inter typeface (SIL Open Font License 1.1)

The app bundles the Latin subset of the Inter typeface (`app/src/main/res/font/inter_*.ttf`), converted from the `@fontsource/inter` 5.3.0 package.

- Source: https://github.com/rsms/inter

```
Copyright 2016 The Inter Project Authors (https://github.com/rsms/inter) Inter-Italic[opsz,wght].ttf: Copyright 2016 The Inter Project Authors (https://github.com/rsms/inter)

This Font Software is licensed under the SIL Open Font License, Version 1.1.
This license is copied below, and is also available with a FAQ at:
http://scripts.sil.org/OFL


-----------------------------------------------------------
SIL OPEN FONT LICENSE Version 1.1 - 26 February 2007
-----------------------------------------------------------

PREAMBLE
The goals of the Open Font License (OFL) are to stimulate worldwide
development of collaborative font projects, to support the font creation
efforts of academic and linguistic communities, and to provide a free and
open framework in which fonts may be shared and improved in partnership
with others.

The OFL allows the licensed fonts to be used, studied, modified and
redistributed freely as long as they are not sold by themselves. The
fonts, including any derivative works, can be bundled, embedded,
redistributed and/or sold with any software provided that any reserved
names are not used by derivative works. The fonts and derivatives,
however, cannot be released under any other type of license. The
requirement for fonts to remain under this license does not apply
to any document created using the fonts or their derivatives.

DEFINITIONS
"Font Software" refers to the set of files released by the Copyright
Holder(s) under this license and clearly marked as such. This may
include source files, build scripts and documentation.

"Reserved Font Name" refers to any names specified as such after the
copyright statement(s).

"Original Version" refers to the collection of Font Software components as
distributed by the Copyright Holder(s).

"Modified Version" refers to any derivative made by adding to, deleting,
or substituting -- in part or in whole -- any of the components of the
Original Version, by changing formats or by porting the Font Software to a
new environment.

"Author" refers to any designer, engineer, programmer, technical
writer or other person who contributed to the Font Software.

PERMISSION & CONDITIONS
Permission is hereby granted, free of charge, to any person obtaining
a copy of the Font Software, to use, study, copy, merge, embed, modify,
redistribute, and sell modified and unmodified copies of the Font
Software, subject to the following conditions:

1) Neither the Font Software nor any of its individual components,
in Original or Modified Versions, may be sold by itself.

2) Original or Modified Versions of the Font Software may be bundled,
redistributed and/or sold with any software, provided that each copy
contains the above copyright notice and this license. These can be
included either as stand-alone text files, human-readable headers or
in the appropriate machine-readable metadata fields within text or
binary files as long as those fields can be easily viewed by the user.

3) No Modified Version of the Font Software may use the Reserved Font
Name(s) unless explicit written permission is granted by the corresponding
Copyright Holder. This restriction only applies to the primary font name as
presented to the users.

4) The name(s) of the Copyright Holder(s) or the Author(s) of the Font
Software shall not be used to promote, endorse or advertise any
Modified Version, except to acknowledge the contribution(s) of the
Copyright Holder(s) and the Author(s) or with their explicit written
permission.

5) The Font Software, modified or unmodified, in part or in whole,
must be distributed entirely under this license, and must not be
distributed under any other license. The requirement for fonts to
remain under this license does not apply to any document created
using the Font Software.

TERMINATION
This license becomes null and void if any of the above conditions are
not met.

DISCLAIMER
THE FONT SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO ANY WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT
OF COPYRIGHT, PATENT, TRADEMARK, OR OTHER RIGHT. IN NO EVENT SHALL THE
COPYRIGHT HOLDER BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
INCLUDING ANY GENERAL, SPECIAL, INDIRECT, INCIDENTAL, OR CONSEQUENTIAL
DAMAGES, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF THE USE OR INABILITY TO USE THE FONT SOFTWARE OR FROM
OTHER DEALINGS IN THE FONT SOFTWARE.
```

## Matrix Transport (Aether-derived, separate executable)

- Upstream source: https://github.com/Floxu1/UAC-SNI-Spoofer-Android/tree/b784ebd149336f4463906509738d354dd9850e23/core/aether
- Upstream Aether crate version: 1.6.0, AGPL-3.0-only. This is the separate Matrix Transport executable; the WARP engine (Aether 2.5.4) is listed under Galaxy Connections runtimes below. Cloudflare quiche components retain their upstream licenses.
- Changes: mandatory MASQUE SPKI authentication, authenticated direct account registration, separate product name and native policy self-test.
- Reproduction and complete corresponding source: `scripts/engines/matrix-transport.sh`, `scripts/transport/harden-source.py`, and `MatrixTransport-source.tar.gz` accompanying releases that contain this executable.
- Upstream copyright, license and trademark notices are preserved in the source archive. No affiliation or endorsement is implied. No upstream logo or branding is used.

## UAC SNI Spoofer Android — Irancell/MCI connection logic (2026-11-14)

- Upstream: https://github.com/Floxu1/UAC-SNI-Spoofer-Android at commit `200de3b` (2.1.2). Copied and adapted with
  the authorization of the MAXIMUS VPN repository owner; the upstream Android app source carries no separate license
  file (its `core/aether` is AGPL-3.0-only, see above). No upstream branding, artwork, servers or credentials are used.
- Adapted logic (rewritten in Kotlin for MAXIMUS's own engines):
  - Iran ClientHello split (`MciConfig.IRAN_HELLO_FINALMASK`, `TLS_FINGERPRINT`/`TLS_CIPHER_SUITES`) and the Irancell
    deep fragment (`IRANCELL_EDGE` maxSplit 100) → `app/src/main/java/com/example/vpn/connectivity/IranHelloSplit.kt`,
    recovery profiles in `RecoveryProfile.kt`, operator order in `NetworkFirewalls.kt`.
  - Saved clean HTTP/2 gateways (`PowCoreConfig.cleanH2File`, core `remember/forget_clean_h2`) →
    `app/src/main/java/com/example/vpn/connections/CleanH2PeerMemory.kt` (per network instead of global).
  - Screen-on warm-up (`UacVpnService.maybePrewarm`) and clean-HTTP/2 speed pick →
    `app/src/main/java/com/example/vpn/connections/AetherPrewarm.kt` and `AetherPrewarmMonitor.kt`.
  - MCI outer plan (MASQUE HTTP/2 with the full ClientHello first; split-hello HTTP/2 as a separate recipe) →
    `ConnectionEngineRunner.MCI_LADDER` / `operatorVariants`.
  - First-verified race (`auto/EchKeyResolver.race`: first verified result wins, the rest are cancelled, one
    deadline) → `app/src/main/java/com/example/vpn/connections/FirstVerifiedRace.kt`, used for the Irancell
    MASQUE H3 + WireGuard race in `ConnectionEngineRunner`.
  - Per-network last-good memory with a TTL (`AdaptiveProfileStore` best/backup routes) and cooling-down entries
    tested last (`MciRouteSelector`) → `app/src/main/java/com/example/vpn/smart/FreezeBook.kt` (keyed by carrier,
    3-day TTL, servers frozen at ~16 KB deferred).
  - Deep-fragment rescue (`AdaptiveCandidatePlanner` "deep-fragment rescue": ClientHello split up to 100 pieces,
    5 ms apart) → `FreezeFailover.DEEP_FRAGMENT_MASK` in `app/src/main/java/com/example/vpn/smart/FreezeFailover.kt`,
    the same-server retry after the ~16 KB freeze (ideas re-implemented; no upstream code copied verbatim).
- No affiliation or endorsement is implied.

### Clean CDN edges: subnet spread and name evidence (2026-11-23)

- Source ideas: UAC SNI Spoofer `app/src/main/java/com/uacspoofer/mobile/vpn/CloudflareEdgeDiscovery.kt`
  (commit `07ca5e1`): backups chosen from other subnets than the best edge (`selectSubnetDiverseEdges`), and the
  addresses the TLS name and Host header resolve to counted as CDN evidence (`DNS_SNI`/`DNS_HOST`).
- Re-implemented in Kotlin, no upstream code copied: `CdnRanges.diverse` (round-robin over /24s) used by
  `CdnCleanIpFinder` and `CleanEdgePlan.candidates`, and the SNI/Host fallback in `CdnEdgeScanner.cdnFor`
  (`app/src/main/java/com/example/vpn/cleanip/`).

### WARP account API lanes in the Aether executable (2026-11-15)

- Source: UAC SNI Spoofer `core/aether/src/oob.rs` (2.0.9: OOB/urgent-byte ClientHello desync methods
  `disoob-byte0-ttl1`, `oob-insni+5-ttl1`, `oob-byte0-nottl` and the Android plain/split variants, TLS 1.2 without
  ALPN first on Android, pinned api.cloudflareclient.com addresses) and `core/aether/src/relay.rs` (WARP calls through
  a user-owned Worker relay, `AETHER_API_RELAY`, raced on Cloudflare IPv4/IPv6 edges, DoH-by-IP answers filtered to
  Cloudflare ranges) at commit `200de3b`, AGPL-3.0-only. Ported and adapted into
  `scripts/connections/aether/maximus_api_lane.rs`, which `scripts/connections/harden-aether.py` adds to the
  separately built Aether executable (2.5.4 since 2027-01-02, 2.5.2 from 2026-12-16) only (never to the Kotlin app). The race in which only the first finished
  TLS handshake sends the account request follows the "OOB API lane" idea of WhiteDNS/WhiteAestherMobile v1.16.0
  (PR #102, AGPL-3.0); no code from it is included. UAC's built-in third-party relay URL is not used: the relay lane
  runs only with the user's own Worker.
- The relay Worker script `app/src/main/assets/warp-relay/worker.js` is MAXIMUS's own code; it speaks UAC's relay
  envelope (`{ok, status, body}`) and requires a per-user `RELAY_KEY`.
- Build 181 (Connect Cloudflare account): the relay Worker `app/src/main/assets/cf-relay/worker.js` is MAXIMUS's own
  code (VLESS request header over a WebSocket to `cloudflare:sockets` `connect()`, TCP only). The VLESS header layout
  follows the public Xray-core protocol description; no code from BPB-Worker-Panel, edgetunnel or other Worker
  projects is included. The app uploads it unchanged (SHA-256 pinned in `CloudflareRelay.WORKER_SHA256`) to the
  user's own Cloudflare account with a per-user id and path as secret bindings.
- Not ported (they do not apply to Aether's own gateway prober without rewriting it): the IPv6 MASQUE
  2606:4700:103::/48 seed, the measured IPv4 MASQUE gateway list, the strict v4/v6 fallback, the ECH fallback blob
  and the MASQUE-H2 fingerprint profile option.

### MASQUE-H2 receive backpressure and socket buffers in the Aether executable (2026-11-22)

- Source idea: UAC SNI Spoofer `core/aether/src/h2_receive.rs` (wait for the netstack queue instead of dropping
  datagrams when it is full) and its `AETHER_MASQUE_H2_SOCKET_TUNING` (1 MB SO_SNDBUF/SO_RCVBUF on the outer HTTP/2
  TCP socket), https://github.com/Floxu1/UAC-SNI-Spoofer-Android, AGPL-3.0-only, reused with the authorization of the
  MAXIMUS VPN repository owner. Rewritten as a source patch in `scripts/connections/harden-aether.py` against
  Aether's `masque_h2.rs` (2.4.0, rebased onto 2.5.2 on 2026-12-16) (separately built AGPL-3.0 executable; its complete corresponding source ships as
  `Aether-source.tar.gz`). No UAC branding, servers or credentials are used.

## Alan-RIP-Dpi — TLS record slicing and Uplink Shield (2026-11-15)

- Upstream: https://github.com/DrAlanK/Alan-RIP-Dpi-Android (v1.6.0, commit `f4810b4`) and
  https://github.com/DrAlanK/Alan-RIP-Dpi-Windows (v1.3.0), MIT License, Copyright (c) 2026 DrAlanK (LabAlan).
  No upstream code, branding or artwork is copied verbatim; the ideas below were reimplemented in Kotlin.
- Adapted ideas:
  - ClientHello record re-framing vectors `sni_dot_3rec` (VEC-17), `fibonacci_7rec` (VEC-20) and
    `chameleon_interleave` (VEC-23) with the two-burst send, from `TlsByteMutator.kt` →
    `app/src/main/java/com/example/vpn/stealth/recordslice/TlsRecordSlicer.kt` (exact ClientHello parser, no
    zero-length records, record versions 0x0301/0x0303 only).
  - The local mutator bridge (Xray outbound → loopback → protected socket), from `FullDuplexMutatorBridge.kt` →
    `app/src/main/java/com/example/vpn/stealth/recordslice/RecordSliceBridge.kt`.
  - "Uplink Shield" (first 16 KB of upload in ~1360 B pieces) → `UplinkShield.kt`, as TCP_MAXSEG on the server
    socket (Xray `sockopt.tcpMaxSeg`) plus paced writes in the bridge.

```
MIT License

Copyright (c) 2026 DrAlanK (LabAlan)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Public WebTunnel bridge metadata

- Bootstrap bridge lines from the user-supplied UAC-SNI-Spoofer-Android source archive, revision b784ebd149336f4463906509738d354dd9850e23, app/src/main/assets/tor/bridges-webtunnel.txt.
- Public network configuration data only. No uptime, operator affiliation or endorsement is claimed. The app tests traffic before using a path.

## CottenDNS / CottenMax beta CLI integration (2026-10-22)

The original MAXIMUS adapter invokes a separately built CottenDNS program from
https://github.com/WhiteDNS/CottenDNS at commit
`ac8e86ed83a5006ab320468daaebe759d9574da6`.
CottenDNS preserves the MIT notices of Amin Mahmoudi (MasterDnsVPN),
NullRoute1970 (StormDNS) and tajirax (CottenDNS). CottenMax includes Soar-derived
components under Apache-2.0; bundled QUIC/qpack notices retain their own terms.
Copies of the upstream notices are in `app/src/main/assets/licenses/cottendns-*`.
The adapter, configuration generator and editor are original MAXIMUS code.
No WhiteDNS-Android proprietary app code, credentials, APK, branding or artwork
has been copied. The CLI and Android UI have different licenses and are separate
projects. A source adapter and build recipe do not establish native/runtime or
carrier verification; see docs/UPSTREAM_INTEGRATION_2026-10-22.fa.md.

## MasterDnsVPN server installer (2026-11-15)

The Install Center's "MasterDNS Server" tool downloads the unmodified official
MasterDnsVPN Linux server release `v2026.11.18.210322-7198b45` (bumped from
`v2026.10.26.100415-5f83ee9` on 2026-11-23; upstream commit 7198b45b86c7) from
https://github.com/masterking32/MasterDnsVPN/releases onto the user's own server
and refuses it unless its SHA-256 matches the value pinned in
`DnsServerScripts.kt`. The binary is not bundled in the app. The installer
script, configuration edits, systemd unit and profile/link generation are
original MAXIMUS code; upstream `server_linux_install.sh` is not used. The
phone connects with the CottenDNS client in its MasterDNS mode (see the
CottenDNS section above).

Pinned SHA-256 (from the upstream release asset digests, re-verified by download):
`MasterDnsVPN_Server_Linux_AMD64.zip` d0f455ac87afb31010dbc9203d74c3ca24eed52b728873694d10d04b4fd24b06,
`MasterDnsVPN_Server_Linux_ARM64.zip` 5f284644af2b2b3a747473a1a9df694fced10592ced0e5847fb77226fbb73895.
Only amd64 and arm64 servers are supported by the installer. Upstream's new
FastStart mode is a MasterDnsVPN *client* feature; the server has no matching
option, and the phone side uses the CottenDNS client, so nothing changes there.

MasterDnsVPN is distributed under the MIT License:

```
MIT License

Copyright (c) 2026 Amin Mahmoudi

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Optional Linux server spoof carrier

MAXIMUS can install ParsaKSH/spoof-tunnel v3.1.0-beta.0 on explicitly selected managed servers.
Upstream: https://github.com/ParsaKSH/spoof-tunnel — Apache-2.0.
The original upstream binary is SHA-256 pinned separately for amd64 and arm64; it is not linked into the Android APK.
The license is included at app/src/main/assets/licenses/spoof-tunnel-Apache-2.0.txt.
The MAXIMUS integration is original code; no Hashem Pro panel code or licensing logic is copied.

## BackPack tunnel engine (managed servers, AGPL-3.0)

Maximus Tunnel can install BackPack v2.2.0 (by AminMGMT) on the user's own Iran and abroad servers as a second
tunnel engine (reverse tunnel: main link or standby backup). Upstream: https://github.com/AminMGMT/BackPack — GNU
Affero General Public License v3.0 (the same license as MAXIMUS VPN). The unmodified official release archives
(`backpack_linux_amd64.tar.gz`, `backpack_linux_arm64.tar.gz`) are downloaded from that project's GitHub release and
SHA-256 pinned in `BackPackScripts.kt` (the values of its published `SHA256SUMS`); BackPack is not linked into or
shipped with the Android APK, and its corresponding source is the upstream `v2.2.0` tag. The MAXIMUS integration
(config rendering, install, status and uninstall scripts) is original code written from BackPack's documentation and
its `tunnelspec` preset values; no BackPack code is copied. BackPack is not developed or endorsed by the MAXIMUS VPN
maintainers.

## ByeDPI

The separate native fake-SNI helper is built from hufrea/byedpi at 306b65d4acb3d9b1bb253974867287fb677b13be (MIT). MAXIMUS restricts its outgoing TCP destination to the selected endpoint. The complete license is included in assets/licenses/byedpi-MIT.txt.


## sing-box 1.14.13

The APK distributes the unmodified official Android sing-box executable as a separate
program, reached through an authenticated loopback SOCKS connection. It is not linked
into the application. Copyright SagerNet and contributors; GPL-3.0-or-later.

- Exact upstream source: https://github.com/SagerNet/sing-box/tree/36c518d82febfc36a2ce65ab5557ab14948e9afa
- Corresponding source download: https://github.com/SagerNet/sing-box/archive/36c518d82febfc36a2ce65ab5557ab14948e9afa.tar.gz
- Official executables: https://github.com/SagerNet/sing-box/releases/tag/v1.14.13
- License in the APK: assets/licenses/sing-box-GPL-3.0.txt
- Asset SHA-256 verification: scripts/engines/singbox.sh. No local modifications.

The application's license does not restrict recipients' rights in this separate program.

## Galaxy Connections runtimes

* Aether 2.5.4, patterniha/Aether (the PattNG fork) revision `84b2eb3c1a7d8f6135c5b1d40bb71baa0ecfaa6c`, the commit tagged `v2.5.4` (https://github.com/patterniha/Aether/releases/tag/v2.5.4; release 2026-12-14; bumped from 2.4.0 `d58f9d56` on 2026-12-16, no new Rust crates in its Cargo.lock), AGPL-3.0-only. Used features added in 2.5: HTTP/3 openers (`--opener`), several MASQUE server names (`--masque-sni a,b,c`), the HTTP/3 handshake through Psiphon (`--handshake-via`, Psiphon is the separately listed psiphon-tunnel-core, GPL-3.0) and the NAT64 exit for WireGuard over MASQUE (`--nat64`). Modified for authenticated account HTTPS, mandatory MASQUE gateway SPKI pins, per-session SOCKS5 authentication and the WARP account API lanes (OOB ClientHello desync and user-owned Worker relay, adapted from UAC SNI Spoofer 200de3b, AGPL-3.0-only, see the UAC section above). Complete corresponding source with locked vendored dependencies is distributed as `Aether-source.tar.gz` beside each APK; since 2026-11-15 it also carries the added source file under `MAXIMUS_PATCH_FILES/`. Build and patch: scripts/engines/aether.sh, scripts/connections/harden-aether.py and scripts/connections/aether/maximus_api_lane.rs. The Windows app downloads the same revision with the same patch, built for x86_64-pc-windows-msvc by scripts/windows/build-aether.sh, as `MAXIMUS-VPN-Windows-engine-aether-2.5.2-*.zip` (aether.exe, LICENSE.txt, TRADEMARK.md, SOURCE.txt and the patch files); its corresponding source is the same `Aether-source.tar.gz`.
* Direct Serverless uses the separate patterniha/Xray-core executable, revision `0ede5d30e0907e4c3a922daf79ebcaf1e8118040` (v26.12.30, the lightweight tag `v26.12.30`; bumped from v26.12.20 `ee532fc6` on 2027-01-01), MPL-2.0, distributed with `Serverless-source.tar.gz`. Since v26.12.1 it accepts only the flat proxy-outbound form, so the app writes its configs for it in that form (vpn/sidecar/ForkConfigFormat); v26.12.1 added the `ttl` dialMode that the Serverless "ttl" preset uses, and v26.12.14 the `Decoy222` dialMode (rootless decoy-ClientHello SNI spoofing with a per-server TTL, Linux/Android) that the Serverless "decoy" preset uses, plus OOB reliability fixes (an urgent write waits for the peer's ACK; a short urgent send fails instead of corrupting the stream); v26.12.20 rewrote the `Decoy222` grammar (methods `hello`, `swap`, `hex`, `get`, `post`, `embed`; the drop word is optional; `hellostart`, `hostname` and `auto-ipopt` were removed) and added Windows support. Its windows/amd64 and windows/386 builds (the Windows downloadable Serverless engine) embed the unmodified WinDivert 2.2.2 driver (`WinDivert64.sys` SHA-256 `8da085332782708d8767bcace5327a6ec7283c17cfb85e40b03cd2323a90ddc2`, `WinDivert32.sys` `2f43f4251be4d72dd56c91bf6cce475d379eb9ba6c4dda2be3022ea633d5e807`, identical to basil00/WinDivert release `WinDivert-2.2.2-A.zip`), dual-licensed LGPL-3.0 or GPL-2.0; its license is `transport/internet/decoy/windivert/assets/LICENSE.txt` in `Serverless-source.tar.gz`, and its source is https://github.com/basil00/WinDivert/tree/v2.2.2. The driver is only installed when a `Decoy222` dialMode runs on Windows as administrator; the Android builds do not carry it. Its profiles originate in patterniha/Serverless-for-Iran revision `9b62ddf9e8bc83432d4b0bcf8be4c963bc8cb300` (v65, GPL-3.0), with the original license in assets/serverless/LICENSE.txt. MAXIMUS adapts loopback authentication, retains the TCP masks and OOB profiles, and uses authenticated DoH and original destination addresses in place of the desktop profiles’ DNS repacking and edge redirection (so the v65 edge address change in the `*.redirect` hosts does not apply), and keeps DNS-over-TLS (port 853) open for Android Private DNS.

* SOAR DNS tunnel client: getlantern/soar revision `5beedbb3b14b966fff8045ee0892b66ca035dcfb` (v0.2.7), Apache-2.0 (assets/licenses/soar-Apache-2.0.txt), built unmodified with the original MAXIMUS SOCKS adapter in tools/soar-client by scripts/engines/soar.sh. The optional personal-server installer (panels/servers/DnsServerScripts) installs `soar-server` v0.2.6 from the Go module proxy.

* RegionHop 1.27.0, freeb5d/regionhop revision `d5798d80f77fa6f40406ba30886d810c3c462147`, MIT. The optional VPS installer downloads checksum-pinned upstream components. The upstream Psiphon and Xray binaries retain their respective upstream licenses; release and source provenance remain available from that upstream release. No user deployment config or API token is bundled.

## patterniha link fields and the fork Xray sidecar (2026-11-23)

- The fork Xray sidecar (vpn/sidecar/ForkXraySidecar) runs the same patterniha/Xray-core executable as Direct Serverless (revision `0ede5d30e0907e4c3a922daf79ebcaf1e8118040`, v26.12.30, MPL-2.0, see above). The `dialMode` check in vpn/engine/PatternihaFields is written from the grammar documented in its transport/internet/dialmode.go; the TLS-complete Happy Eyeballs settings in vpn/sidecar/ForkHappyEyeballs follow the JSON names in its infra/conf; no code is copied.
- [patterniha/PattN at 4a3369a](https://github.com/patterniha/PattN/tree/4a3369a) (GPL-3.0, a v2rayN fork) was read as a reference only, no code copied: its share-link keys (`dialMode`, `tut`, `esr`, `cp`, `cs`, `vcn`, `pcs`, `fm`, `echOutbound`, also inside VMess JSON), its rule that `tcpUserTimeout` is written only where the outbound connects over TCP, and its use of `echOutbound` as the `echSockopt.dialerProxy` of the ECH config lookup.

## Aether gateway discovery and retry references

- [patterniha/PattNG at b968895](https://github.com/patterniha/PattNG/blob/b968895101455e2866be3994b3e4cb5265895972/V2rayNG/app/src/main/java/com/v2ray/ang/core/AetherCoreManager.kt) uses fresh discovery with quick reconnect disabled. MAXIMUS applies that behavior to the HTTP/2 split attempt with an unpinned gateway.
- [WhiteDNS/WhiteAesther at 4965e40](https://github.com/WhiteDNS/WhiteAesther/blob/4965e40432d4a17b5271c1a0ecb7959c4043cbe3/src-tauri/src/core_supervisor.rs) provides the model for budgeting discovery and tunnel startup. [WhiteAestherMobile at f9003f5](https://github.com/WhiteDNS/WhiteAestherMobile/blob/f9003f5eb7010bfa74d5b59d8c429a045163827e/app/src/main/java/com/whitedns/whiteaesther/core/NativeEndpointDiscovery.kt) provides the model for reporting authenticated discovery separately from traffic confirmation.
- [CluvexStudio/Aether v2.4.0](https://github.com/CluvexStudio/Aether/tree/v2.4.0) provides the bundled scanner, Turbo mode and transport validation. MAXIMUS exposes its exhausted-scan result to the Android connection plan.

## WhiteAestherMobile and ZedSecure — per-app routing (2026-11-15)

- Upstream: https://github.com/WhiteDNS/WhiteAestherMobile at commit `6e2ade9e86c5f66194c66e6be1e23b40677c2db2`
  (`main`, read 2026-11-15; files `data/SplitTunnel.kt`, `data/InstalledApps.kt`, `ui/SplitTunnelScreen.kt`),
  GNU Affero General Public License v3.0. Copied and adapted into `app/src/main/java/com/example/vpn/routing/`
  (`SplitTunnel.kt`, `InstalledApps.kt`) and `ui/settings/SplitTunnelPage.kt`.
- The rule that keeps the app's own traffic inside the tunnel in "only selected apps" mode when the engine runs
  in-process follows ZedSecure (https://github.com/CluvexStudio/ZedSecure, commit `201e82ce18a41696a811ccc5b2e6b913d10edfc7`,
  `ZedVpnService.applyAppRules`), GNU Affero General Public License v3.0.
- Changes: plain-English labels, Maximus settings components, a plan object that never mixes allow and deny
  calls, and the "Leave Iranian apps outside" suggestion (`IranianApps.kt`, Maximus's own code).

## ZedSecure and WhiteAestherMobile — connect on boot, widget, background running (2026-11-15)

- `app/src/main/java/com/example/vpn/boot/BootReceiver.kt` is adapted from ZedSecure
  (https://github.com/CluvexStudio/ZedSecure, commit `201e82ce18a41696a811ccc5b2e6b913d10edfc7`,
  `core/BootReceiver.kt`), GNU Affero General Public License v3.0.
- The home-screen widget and the "Background running" (battery-optimisation exemption) row follow ZedSecure's
  `ZedWidgetProvider` and WhiteAestherMobile's `AetherWidgetProvider` / background-running card
  (https://github.com/WhiteDNS/WhiteAestherMobile, commit `6e2ade9e86c5f66194c66e6be1e23b40677c2db2`), both
  AGPL-3.0; the widget, `QuickConnect`, `BootPolicy` and `BackgroundRunning` code is Maximus's own.
- No affiliation or endorsement is implied.

## ZedSecure — per-network DNS resolver scanner (2026-11-22)

- `app/src/main/java/com/example/vpn/dns/ResolverScanner.kt` re-writes in Kotlin the probe set (UDP/53, TCP/53,
  DoT/853), the hijack and interception checks and the capped 0–100 resolver score of ZedSecure's resolver scanner
  (https://github.com/CluvexStudio/ZedSecure, `shared/src/commonMain/kotlin/dev/cluvex/zedsecure/scan/DnsScan.kt`,
  `DnsPack.kt`) and ZedSecure-Cores `zedscan/src/score.rs` (https://github.com/CluvexStudio/ZedSecure-Cores, tag
  `zedscan-r2`), GNU Affero General Public License v3.0 (or later). The weights, candidate lists, the per-network
  pool (`VerifiedResolverPool.kt`) and how DNS-tunnel profiles use it (`DnsTunnelResolverOrder`) are Maximus's own.
- No affiliation or endorsement is implied.

## Lantern Radiance

The Android release build script fetches [Radiance](https://github.com/getlantern/radiance) at
`7c7c116dcef325025021f3fe98e2c24aad7210a8` under GPL-3.0. The separate executable is built with
Radiance's SOCKS-only mode, the entry point and loopback authentication change under
`scripts/radiance/`. The APK bundles the executable and its corresponding source is supplied as `Radiance-source.tar.gz`.


## Psiphon public bootstrap profile

`app/src/main/assets/psiphon/public-config.json` is copied verbatim from
[LML VPN v1.0.2-preview](https://github.com/nukesamp-crypto/LML-VPN/blob/v1.0.2-preview/desktop/resources/bin/psiphon-default.json),
SHA-256 `487a7a0546437d46a06a8f14ad6fdf2d6857456755d4408dc805e23ba15d7fc0`.
[LML credits the profile and bootstrap data to MehrON](https://github.com/nukesamp-crypto/LML-VPN/blob/v1.0.2-preview/THIRD-PARTY-NOTICES.md)
under GPL-3.0. Network availability depends on the upstream service.

## AmneziaWG userspace executable

The Android release builds [amneziawg-go](https://github.com/amnezia-vpn/amneziawg-go/tree/1015ffbe5c7c17b1911521bdd9c8f63b8bfc5c11) from the pinned upstream revision.
The executable retains upstream's MIT license. The corresponding copyright and permission notice is included in this repository at `app/src/main/assets/licenses/amneziawg-go.LICENSE`.

## Free config list sources (tools/aggregator/sources/sources.json, 2026-11-22)

The free config list workflow (`.github/workflows/free-configs.yml`) reads published subscription files from
these public repositories at run time. No code from them is copied into this repository or the app; their
entries are treated as untrusted input, filtered and tested before anything is published. Each is
distributed under the MIT License (copyright its respective authors; the MIT text is reproduced above
under "MIT License (libXray)"):

- patterniha/Free-Configs — https://github.com/patterniha/Free-Configs (`configs.txt`)
- 0xRadikal/Free-v2ray-Configs — https://github.com/0xRadikal/Free-v2ray-Configs (`verified/configs.txt`)
- itsyebekhe/PSG — https://github.com/itsyebekhe/PSG (`subscriptions/xray/mix`)
- 4n0nymou3/multi-proxy-config-fetcher — https://github.com/4n0nymou3/multi-proxy-config-fetcher (`configs/proxy_configs_tested.txt`)
- luxxuria/harvester — https://github.com/luxxuria/harvester (`ping_tested.txt`)

The Epodonios and ebrasha lists were removed on 2026-11-22 because their files no longer exist (HTTP 404).

## Iran GeoFiles — Chocolate4U/Iran-v2ray-rules (2026-11-22)

The APK bundles three unmodified data files from the Chocolate4U/Iran-v2ray-rules release
`202701011308`, used by Xray-core for `geoip:` / `geosite:` routing rules. They are data, not code,
and are distributed under the GNU General Public License v3.0 (full text in the APK at
`assets/licenses/sing-box-GPL-3.0.txt` and at https://www.gnu.org/licenses/gpl-3.0.txt).

- Source: https://github.com/Chocolate4U/Iran-v2ray-rules (release https://github.com/Chocolate4U/Iran-v2ray-rules/releases/tag/202701011308)
- Files in the APK: `assets/geo/geoip-lite.dat` (SHA-256 `326ef58c98967d33f7103e650a732bcf522ae875e17dc9ac1170d6911b9444ff`),
  `assets/geo/geosite-lite.dat` (`cb8f8fbb20457ee3bbd9cbd975e04398fe89d55e6a12b068abbfccaf211a294b`),
  `assets/geo/geoip-services.dat` (`e3a30faad057c2999634547b9ef1c6f54949114d0c4b3a35bc9dd867aaa19e1d`).
- `scripts/fetch-geofiles.sh` re-downloads them and checks each against the release's `.sha256sum` file and the pinned hash.
- The lists are compiled upstream from v2fly domain-list-community, MaxMind/IP2Location data and the
  maintainers' own Iranian domain and IP lists; see the upstream README for each source's terms.

## Windows desktop app (Windows x64, `desktop/`)

The Windows 11 x64 build (MSI and portable ZIP, produced by `.github/workflows/windows-desktop.yml`) bundles these
separate programs next to the app; each runs as its own process and is reached only over a local port or, for
wintun, through its published API. None is linked into the MAXIMUS code.

- **Radiance (Lantern)**, commit `7c7c116dcef325025021f3fe98e2c24aad7210a8` of https://github.com/getlantern/radiance,
  GNU General Public License v3.0. Built for windows/amd64 by `scripts/radiance/build-windows.sh` (same commit and
  the same authenticated-listener source change as the Android build). The complete corresponding source, including
  that change and vendored dependencies, is produced by CI as `Radiance-windows-source.tar.gz` (workflow artifact
  `windows-engines-source`).
- **Psiphon tunnel-core**, the same commit and module checksum as the Android build above, GPL-3.0, built for
  windows/amd64 by `ENGINE_TARGET=windows-amd64 scripts/engines/psiphon.sh` (without the Android link-DNS change).
  The bundled `psiphon/public-config.json` network settings are issued by Psiphon Inc.
- **sing-box 1.14.7**, GNU General Public License v3.0 or later: the unmodified official `sing-box.exe` and
  `libcronet.dll` from `sing-box-1.14.7-windows-amd64.zip` (SHA-256
  `61b1041bf371c8c275fca15987419110a1a4f4fae3221d89b40c6b4b84cb9924`, fetched by `scripts/windows/fetch-singbox.sh`).
  Source: https://github.com/SagerNet/sing-box/releases/tag/v1.14.7; its license ships as `sing-box-LICENSE.txt`.
- **Wintun 0.14.1** (`wintun.dll`, amd64), Copyright © WireGuard LLC, from https://www.wintun.net/builds/wintun-0.14.1.zip
  (SHA-256 `07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51`, fetched by
  `scripts/windows/fetch-wintun.sh`). Redistributed unmodified under the Wintun **Prebuilt Binaries License**, which
  permits distribution alongside software that uses Wintun only through its API (`wintun.h`), as sing-box does. The
  full license text ships next to the DLL as `wintun-LICENSE.txt`.
- The desktop UI uses Compose Multiplatform (JetBrains, Apache License 2.0), kotlinx.serialization and
  kotlinx.coroutines (Apache License 2.0) and JNA (Apache License 2.0 / LGPL-2.1). QR code images are read with
  ZXing core 3.5.3 (https://github.com/zxing/zxing, Apache License 2.0), the same library as the Android app.
- **UI font "Maximus UI"** (`desktop/src/main/resources/fonts/`): the Android app's Inter (above) merged with
  **Noto Sans Arabic v2.013** (Copyright 2022 The Noto Project Authors, https://github.com/notofonts/arabic), both SIL
  Open Font License 1.1 without Reserved Font Names, by `scripts/windows/build-ui-fonts.py`; the license ships as
  `fonts/OFL.txt`.
- **Material icons** (`desktop/.../ui/icons/MaterialIcons.kt`): the path data of the ~85 Material icons the Android app
  uses, from `org.jetbrains.compose.material:material-icons-{core,extended}-desktop` 1.7.3 sources (Apache License 2.0,
  The Android Open Source Project).
- **Installers**: the MSI is built by jpackage with WiX Toolset 3 (`desktop/packaging/wix/main.wxs` is jpackage's
  template, GPL-2.0 with the Classpath Exception, plus the Maximus bitmaps and launch box); the Setup (`setup.exe`) is
  built with Inno Setup 6.7 (Inno Setup License) and its unofficial Farsi translation (`desktop/packaging/inno/Farsi.isl`,
  from jrsoftware/issrc tag `is-6_7_1`).
- **Downloadable engines** (not in the installers; downloaded in-app from this project's GitHub releases as
  `MAXIMUS-VPN-Windows-engine-<id>-<version>-<sha12>.zip`, checked against the manifest pinned in the app, built by
  `scripts/windows/build-downloadable-engines.sh`): the **Tor Expert Bundle 16.0.4** for windows-x86_64 (tor, BSD-3-Clause;
  lyrebird, BSD-3-Clause with GPL-3.0 parts; licences in its `docs/`), unmodified, SHA-256 pinned in
  `scripts/engines/tor-expert-bundle.sh`; **usque v4.2.1** (MIT, built from tag commit `6aa03fc9` with the MAXIMUS patch, including the `fe515ae` fail-closed pin backport, by `scripts/engines/usque.sh`);
  **Xray-core v26.12.31** (MPL-2.0, official `Xray-windows-64.zip`, SHA-256
  `541f954e95784443e84a0fe5fd09d636d139e155273b095cd810adc008bcd4b3`; its `LICENSE` ships in the ZIP); patterniha's
  **Xray fork v26.12.30** ("Serverless", MPL-2.0, commit `0ede5d30`, `scripts/engines/serverless.sh`; corresponding source as
  `Serverless-source.tar.gz` on the release; embeds the WinDivert 2.2.2 driver, LGPL-3.0 or GPL-2.0, see Galaxy Connections runtimes); **Mihomo v1.19.36** (GPL-3.0, `scripts/engines/mihomo.sh`); **dnstt**
  `v1.20260501.0` with this project's patches (CC0-1.0, `scripts/engines/dnstt.sh`).

## Cinzel typeface (SIL Open Font License 1.1) — Windows installer artwork only

`scripts/windows/brand-fonts/Cinzel.ttf` (google/fonts `ofl/cinzel`, Copyright 2020 The Cinzel Project Authors,
https://github.com/NDISCOVER/Cinzel) sets the "MAXIMUS VPN" wordmark in the Windows installer images made by
`scripts/windows/make-brand.py`. The font itself is not shipped in the app or the installers; licence text in
`scripts/windows/brand-fonts/OFL.txt`.

## Windows desktop features: config finder, routing, flags, proxy mode, chains, gateway (2026-11-30)

- **Config finder channel list** (`core/src/main/resources/finder/telegram-channels.txt`, 400 public Telegram channel
  names): taken from the bounded list in
  [LML VPN v1.0.2-preview](https://github.com/nukesamp-crypto/LML-VPN/blob/bae910488862635db93a6811f25ca8e55066ba12/desktop/lib/telegram-channels.cjs)
  (GPL-3.0, commit `bae910488862635db93a6811f25ca8e55066ba12`), which LML derives in part from these MIT-licensed lists;
  their licence texts are in `licenses/config-finder/`:
  - BlackKnight, copyright © 2025 SoroushImanian,
    [channel.php at 942ab4f80dc7](https://github.com/mrspennydoye/BlackKnight/blob/942ab4f80dc7ca736aecfc00f2d6158c7b370156/channel.php)
    (`BLACKKNIGHT-MIT.txt`);
  - Telegram V2Ray Configs Collector, copyright © 2025 Mohamadᶠᵍ,
    [telegram_channels.json at 9d67b020a5e1](https://github.com/mohamadfg-dev/telegram-v2ray-configs-collector/blob/9d67b020a5e14aa58f4d43e077a4db006620997f/telegram_channels.json)
    (`TELEGRAM-COLLECTOR-MIT.txt`);
  - Telegram Configs Collector, copyright © 2023 Soroush Mirzaei,
    [telegram channels.json at 2213d0221fb9](https://github.com/0xjavid/telegram-configs-collector/blob/2213d0221fb9103d63eb7b6665e687b04bc3a9fd/telegram%20channels.json)
    (`SOROUSH-COLLECTOR-MIT.txt`).
  The finder's method (public channel preview pages `t.me/s/<channel>` fetched through Google's translate proxy host,
  every candidate tested in its own isolated core before it is kept) follows LML's config search; no LML code was
  copied (MAXIMUS is GPL-3.0 as well). Channels and the configs they post are independently operated and untrusted;
  Google may see the requested channel names.
- **flag-icons 7.5.0**, MIT, copyright © 2013 Panayiotis Lipiridis and contributors,
  https://github.com/lipis/flag-icons/tree/v7.5.0: the 4×3 SVG flags in `desktop/src/main/resources/flags/`,
  unmodified. Licence: `licenses/flags/FLAG-ICONS-MIT.txt`.
- **geoip rule-set** `geoip-ir.srs` from
  [SagerNet/sing-geoip at 66c864fcfe15](https://github.com/SagerNet/sing-geoip/tree/66c864fcfe1535549e0658569cb514dbd35756ba)
  (SHA-256 `c32fcd6d71efeb283f36ce255511b0327ff5b4780c2a856e530b7495d83c50a2`, fetched by
  `scripts/windows/fetch-rulesets.sh`). Its data is built from MaxMind GeoLite2 Country (via Dreamacro/maxmind-geoip):
  *This product includes GeoLite Data created by MaxMind, available from https://www.maxmind.com.* Distributed under
  Creative Commons Attribution-ShareAlike 4.0 (`licenses/routing/GEOIP-CC-BY-SA-4.0.txt`); MaxMind's GeoLite End User
  License Agreement, which incorporates CC BY-SA 4.0, also applies to GeoLite data.
- **geosite rule-set** `geosite-category-ir.srs` from
  [SagerNet/sing-geosite at 1ae348bfa409](https://github.com/SagerNet/sing-geosite/tree/1ae348bfa40900bb34003b9e01c5f9d085fc0f6b)
  (SHA-256 `1466772407db3baad2ad3ecfcb9d020ff428c91cc4a57f27d1c207c4594dfb19`), generated from
  v2fly/domain-list-community, MIT, copyright © 2018-2019 V2Ray (`licenses/routing/GEOSITE-MIT.txt`).
- **PattN behaviour reference**: [patterniha/PattN at 75e5cd6](https://github.com/patterniha/PattN/tree/75e5cd6a3f59b59f8e07c5064e707701821b8d52)
  (GPL-3.0, a v2rayN fork) was read as a reference only, no code copied: system-proxy mode beside TUN mode, proxy
  chains (dialer-proxy front hop), the per-link TLS options already listed in the patterniha section above, and
  `fp=unsafe` meaning plain Go TLS. The LAN gateway (sharing the local mixed proxy with devices on the same network,
  off by default) and the "Iranian sites and IPs direct" routing switch follow the same v2rayN/PattN behaviour.
- **Cinzel**: see the Cinzel section above (SIL Open Font License 1.1, installer artwork only).

## Maximus Manager (Android, `app/src/main/java/com/example/manager/`)

- SSH uses JSch (mwiede fork) `2.28.9`, BSD 3-Clause License, https://github.com/mwiede/jsch.
- Ed25519 SSH keys (generating, loading and signing) use Bouncy Castle `bcprov-jdk18on` `1.81`, MIT License
  (https://www.bouncycastle.org/licence.html), through JSch's own `com.jcraft.jsch.bc` classes.
- The manager's installers are MAXIMUS's own scripts. Upstream projects (3X-UI, Marzban, Hiddify Manager, sing-box,
  AdGuard Home) are downloaded on the user's own server at install time, from their official releases or install
  commands, checked against SHA-256 values pinned in the app where the project publishes fixed files. None of their
  code is copied into this repository. Hiddify's apps and manager were read for ideas only.

## Maximus Tunnel upgrade — ideas from Iran tunnel projects (2026-12-07)

No code was copied. The tunnel still runs only the pinned Xray-core (MPL-2.0, above) and Hysteria
builds; the following features were reimplemented in this project's own Kotlin and shell after
reading the projects' public documentation:

- REALITY Mux (pooled, multiplexed link: a few warm connections carry every stream) — the
  connection pool and `tcpmux`/`mux_con` of [Backhaul](https://github.com/Musixal/Backhaul)
  (AGPL-3.0) and `transport.tcpMux` / `poolCount` of [frp](https://github.com/fatedier/frp)
  (Apache-2.0); realised with Xray's own mux.
- Port forwarding with port ranges (`8443=host:443`, `2000-2010=host:53`) — Backhaul's `ports`
  list and frp's port range mapping; realised with Xray dokodemo-door inbounds.
- TCP keepalive defaults (20 s idle, 8 s interval) — [rathole](https://github.com/rapiz1/rathole)
  (Apache-2.0) `keepalive_secs` / `keepalive_interval`.
- Watchdog that restarts after 3 failed checks — frp `healthCheck.maxFailed`, with retry backoff as
  in Backhaul's `retry_interval`.
- Whole-server TCP tuning on the Iran side (BBR, fq, buffers) — Backhaul's optimisations (`skip_optz`)
  and [WaterWall](https://github.com/radkesvat/WaterWall) (MPL-2.0) `tcp-tune`.

## Maximus Tunnel hardening (2026-12-16)

The server programs for Maximus Tunnel (`scripts/server-tools/build.sh`, release `server-tools-v4`, which also carries
v3's dnstt-server with the custom query-name alphabet) now build
Xray-core `v26.11.9` (commit `676eaf66f8f05d4d558ee7a74b4736623d3feeb9`, Mozilla Public License 2.0, above) instead
of `v26.9.9`, the same release as the bundled libXray, so the phone and both servers run one Xray version.
Hysteria (MIT), dnstt-server (as patched in v3) and the SOCKS helper were unchanged in v4 (see the 2026-12-22 update below). No code was copied; the hardened link only uses
Xray's own features: the observatory (10 s probes) with the leastPing balancer and Hysteria2 as fallback, XHTTP `xmux` connection recycling and
`xPaddingBytes`, and per-way REALITY camouflage sites that rotate with the existing port rotation. MPL-2.0 is
compatible with this project's AGPL-3.0-only licence (MPL-2.0 section 3.3, the program is used unmodified as a
separate executable).

## Iranian ISP address ranges — IPtoASN database (2026-12-16)

The APK and the Windows core bundle `assets/iran/operators.txt` (SHA-256 `0286bdd9e48035d4946f8102ead5bb86bddd7c752f7b52655b4a078cb01b5e99` at the time of writing): the IPv4/IPv6
ranges announced by six Iranian ISPs (MCI AS197207, MTN Irancell AS44244, TCI AS58224, Shatel AS31549, Asiatech AS43754,
Rightel AS57218). It is used only on the device, to name the ISP of the device's own public address for Smart Connect's
block classification (`BlockSignature`); no address is sent to any lookup service.

- Source: the IPtoASN database by Frank Denis, https://iptoasn.com/ (`ip2asn-combined.tsv.gz`), filtered to those ASNs
  and collapsed to CIDRs by `scripts/data/iran-operators.py` (this project's own code, AGPL-3.0-only).
- Licence of the data: Open Data Commons Public Domain Dedication and License (PDDL) v1.0,
  https://opendatacommons.org/licenses/pddl/1-0/ — no conditions; credited here anyway. Compatible with AGPL-3.0.
- RIPEstat (RIPE NCC) data is deliberately not used for the bundled file: the RIPEstat Service Terms and Conditions,
  Article 3.3 (https://www.ripe.net/about-us/legal/ripestat-service-terms-and-conditions), do not allow re-distributing
  RIPEstat Data.
- The per-ISP block patterns (`BlockSignature`, `BlockAwareOrder`) follow the findings MahsaNet published in its IRGFW
  reports (https://github.com/net4people/bbs/issues/692); only the observations are used, no code or data was copied.

## Server tools security update (2026-12-22)

Release `server-tools-v6` of the Install Center server programs (`scripts/server-tools/build.sh`) builds dnstt-server,
Hysteria and the SOCKS helper with Go `go1.26.12` (BSD 3-Clause, https://go.dev/LICENSE) instead of `go1.26.8`, for
GO-2026-6607 / CVE-2026-97031 (crypto/tls ECH memory exhaustion reachable through the Hysteria2 server's QUIC handshake),
and moves the Hysteria2 server from `v2.13.0` to `v2.14.1` (MIT License, https://github.com/apernet/hysteria, modules
`app/v2`, `core/v2` and `extras/v2`, checked against the Go checksum database and the `h1:` hashes pinned in the
script). Xray-core stays `v26.11.9` built with Go `go1.27.2`, byte for byte the same files as in v4. No code was
copied; the programs are used unmodified (dnstt-server keeps this project's two patches) as separate executables.

## Server tools Xray update (2027-01-02)

Release `server-tools-v7` moves the Maximus Tunnel / Maximus Manager server Xray from `v26.11.9` to Xray-core
`v26.12.31` (commit `b1ed35bdafa1625a8764fe8df95009fc66df0841`, Mozilla Public License 2.0, module hash
`h1:VTk7xyocfeLQoiRv112eddNN8h64XVEvzviPz6OySpo=` checked against the Go checksum database), built with Go `go1.27.5`,
the same release as the bundled libXray v26.12.31. dnstt-server, Hysteria `v2.14.2` and the SOCKS helper are byte for
byte the files of v6. No code was copied; Xray is used unmodified as a separate executable.

Panels (`app/src/main/java/com/example/panels/`) now installs 3X-UI `v3.13.5` (GPL-3.0, https://github.com/MHSanaei/3x-ui,
installer pinned to the release commit `8557685aa14feee51c69e1668890678bd0292380`), the same release Maximus Manager
installs, instead of `v3.8.5`. 3X-UI is downloaded and run on the user's own server only; none of its code is in this
repository.

- Test fixture only (not shipped in the app or the Worker): `tools/telegram-bot/fixtures/attestation-google-sample-tee.json`
  holds a sample Android Key Attestation certificate chain from https://github.com/google/android-key-attestation
  (`src/test/resources/der/algorithm_EC_SecurityLevel_TEE`), Copyright Google LLC, Apache License 2.0
  (https://www.apache.org/licenses/LICENSE-2.0).

## VIP world map — Natural Earth (2026-12-25)

The VIP map assets `app/src/main/assets/vip/vip_world.txt` (land outlines) and `vip_dots.txt` (dotted landmass) are
derived from Natural Earth 1:50m Admin 0 – Countries (public domain, https://www.naturalearthdata.com/about/terms-of-use/),
projected and simplified by `scripts/vip-map/gen_world_map.py`. They replace the earlier Europe-only `vip_map.txt`
from the same source.

## Maximus Manager post-quantum options (2026-12-23)

Maximus Manager's Xray and 3X-UI installs can turn on VLESS Encryption (`mlkem768x25519plus`, ML-KEM-768 + X25519)
and REALITY's ML-DSA-65 signature. No code was copied and no library was added: the keys are made on the user's server
by the Xray it already runs (`xray vlessenc`, `xray mldsa65` — Xray-core `v26.11.9`, MPL-2.0, above, whose ML-KEM and
ML-DSA come from the Go standard library's `crypto/mlkem` and `crypto/mldsa`, BSD 3-Clause), or by 3X-UI `v3.13.5`'s
own API (`getNewVlessEnc`, `getNewmldsa65`). The app only writes the configs and links (see
docs/MAXIMUS_MANAGER_POST_QUANTUM.md). `tools/xray-pq-validation/check.py` downloads the same pinned server Xray in CI to
test them.

## DNS mode: VayDNS, Soar/Unbar links, bundled dnstt and Soar (build 228, 2027-01-02)

- VayDNS `v0.4.1` (net2share, https://github.com/net2share/vaydns, Go module `github.com/net2share/vaydns@v0.4.1`,
  checksum `h1:nGvlL8hH20nRYI2gUXCAoQnzmxB9msip1sR+70C7GI4=`), CC0 1.0 Universal (public domain;
  `app/src/main/assets/licenses/vaydns-CC0-1.0.txt`). VayDNS started as a fork of dnstt (David Fifield, CC0). Its
  client `vaydns-client` runs unmodified as a separate program (`libvaydns.so`) reached over a local TCP port, built by
  `scripts/engines/vaydns.sh`. The `vaydns://` link format and `VaydnsSidecar` are this project's own work.
- Unbar (https://github.com/viahamed/unbar, by Break The Barriers), GNU General Public License v3.0, compatible with
  this repository's AGPL-3.0. No Unbar code is copied: `UnbarLinks` reads Unbar's public config interchange
  (`unbar://` links and JSON subscriptions) into Soar profiles for the Soar client already bundled (getlantern/soar,
  Apache-2.0, above). `app/src/main/assets/resolvers/unbar-ir.txt` holds 1,119 Iranian resolver addresses taken from
  Unbar's `core/ir-resolvers.txt` (the ones not already in this app's scanned lists), used only as discovery candidates
  that the app tests on the user's network before use. Unbar is not developed or endorsed by this project, and this
  project is not endorsed by Break The Barriers.
- dnstt and Soar are now packaged in every APK (no longer downloadable engines); their notices above apply unchanged.
