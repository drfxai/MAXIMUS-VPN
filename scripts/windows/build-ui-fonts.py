#!/usr/bin/env python3
"""The desktop app's UI font, "Maximus UI": the Android app's bundled Inter (app/src/main/res/font/inter_*.ttf, Latin)
merged with Noto Sans Arabic (Persian), so one family renders English and Persian text the way the Android app does
(Inter for Latin; a Noto Arabic-script face for Persian, as on Android's system fallback) without Windows falling back
to Segoe UI or Tahoma. Both are SIL OFL 1.1 without Reserved Font Names; the merged font is renamed as the OFL asks.

  python3 scripts/windows/build-ui-fonts.py /path/to/NotoSansArabic-v2.013.zip     (needs fontTools)

Noto Sans Arabic v2.013: https://github.com/notofonts/arabic/releases/tag/NotoSansArabic-v2.013
(zip SHA-256 1301aceaea84c501cf2e6dcfb3182e2328c8eae5725817fcb239672bda7154f1).
Writes desktop/src/main/resources/fonts/MaximusUI-{Regular,Medium,SemiBold,Bold}.ttf (committed).
"""
import hashlib
import io
import os
import sys
import zipfile

from fontTools.merge import Merger, Options
from fontTools.ttLib import TTFont
from fontTools.ttLib.scaleUpem import scale_upem

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
INTER = os.path.join(ROOT, "app", "src", "main", "res", "font")
OUT = os.path.join(ROOT, "desktop", "src", "main", "resources", "fonts")
NOTO_SHA256 = "1301aceaea84c501cf2e6dcfb3182e2328c8eae5725817fcb239672bda7154f1"
WEIGHTS = {"regular": ("Regular", 400), "medium": ("Medium", 500), "semibold": ("SemiBold", 600), "bold": ("Bold", 700)}
HINTING = ["fpgm", "prep", "cvt ", "hdmx", "LTSH", "VDMX"]


def strip(font):
    for t in HINTING:
        if t in font:
            del font[t]


def rename(font, style, weight):
    family = "Maximus UI"
    name = font["name"]
    name.names = [n for n in name.names if n.nameID not in (1, 2, 3, 4, 6, 16, 17)]
    for nid, val in [(1, family if style in ("Regular", "Bold") else f"{family} {style}"),
                     (2, style if style in ("Regular", "Bold") else "Regular"),
                     (3, f"MaximusUI-{style};merged Inter + Noto Sans Arabic"), (4, f"{family} {style}"),
                     (6, f"MaximusUI-{style}"), (16, family), (17, style)]:
        name.setName(val, nid, 3, 1, 0x409)
    font["OS/2"].usWeightClass = weight


def main():
    noto_zip = sys.argv[1]
    data = open(noto_zip, "rb").read()
    if hashlib.sha256(data).hexdigest() != NOTO_SHA256:
        sys.exit("Noto Sans Arabic zip checksum mismatch")
    z = zipfile.ZipFile(io.BytesIO(data))
    os.makedirs(OUT, exist_ok=True)
    tmp = os.path.join(OUT, ".tmp")
    os.makedirs(tmp, exist_ok=True)
    for key, (style, weight) in WEIGHTS.items():
        noto = TTFont(io.BytesIO(z.read(f"NotoSansArabic/hinted/ttf/NotoSansArabic-{style}.ttf")))
        scale_upem(noto, 2048)  # Inter's units per em
        strip(noto)
        noto.save(os.path.join(tmp, "noto.ttf"))
        inter = TTFont(os.path.join(INTER, f"inter_{key}.ttf"))
        strip(inter)
        inter.save(os.path.join(tmp, "inter.ttf"))
        merged = Merger(options=Options(drop_tables=["vhea", "vmtx", "DSIG", "gasp"])).merge(
            [os.path.join(tmp, "inter.ttf"), os.path.join(tmp, "noto.ttf")])
        rename(merged, style, weight)
        merged.save(os.path.join(OUT, f"MaximusUI-{style}.ttf"))
        print(style, len(merged.getBestCmap()), "glyphs mapped")
    for f in os.listdir(tmp):
        os.remove(os.path.join(tmp, f))
    os.rmdir(tmp)


if __name__ == "__main__":
    main()
