#!/usr/bin/env python3
"""Windows brand assets, made from the Android app's own artwork (single source of truth):

  app/src/main/res/drawable-nodpi/img_maximus_emblem.webp  the gold-ring emblem (cyan eyes)

Writes (committed, so CI needs no image tooling):
  desktop/packaging/maximus.ico                 16..256 px: exe, shortcuts, Add/Remove Programs, Setup
  desktop/src/main/resources/brand/*.png        window/taskbar icon, tray icon, header logo, emblem
  desktop/packaging/wix/{dialog,banner}.bmp     WixUI 493x312 / 493x58 bitmaps for the MSI
  desktop/packaging/inno/*.png                    Inno Setup wizard background, side and small images

Run from the repository root: python3 scripts/windows/make-brand.py   (needs Pillow)
"""
import math
import os
import random

from PIL import Image, ImageDraw, ImageFilter, ImageEnhance

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
RES = os.path.join(ROOT, "app", "src", "main", "res")
EMBLEM = os.path.join(RES, "drawable-nodpi", "img_maximus_emblem.webp")
PKG = os.path.join(ROOT, "desktop", "packaging")
BRAND = os.path.join(ROOT, "desktop", "src", "main", "resources", "brand")

# The Android palette (app/src/main/java/com/example/ui/theme/Color.kt) plus the artwork's gold and the emblem's cyan.
BG = (9, 10, 15)          # background 0xFF090A0F
CARD = (22, 23, 32)       # surfaceCard 0xFF161720
GOLD = (212, 166, 74)
GOLD_LIGHT = (240, 208, 128)
CYAN = (34, 211, 238)
IVORY = (250, 247, 240)

random.seed(7)


def emblem_icon(size):
    """App/exe/tray icon: the round emblem, transparent outside the ring; slightly sharpened at small sizes."""
    e = emblem(size)
    if size <= 32:
        rgb = ImageEnhance.Contrast(ImageEnhance.Sharpness(e.convert("RGB")).enhance(1.6)).enhance(1.15).convert("RGBA")
        rgb.putalpha(e.getchannel("A"))
        e = rgb
    return e


def emblem(size):
    e = Image.open(EMBLEM).convert("RGBA")
    return e.resize((size, size), Image.LANCZOS)


FONT = os.path.join(os.path.dirname(__file__), "brand-fonts", "Cinzel.ttf")  # OFL-1.1, brand-fonts/OFL.txt


def wordmark(width):
    """MAXIMUS VPN set as type (Cinzel Bold, OFL), not cut from the raster artwork: drawn 4x larger and reduced so it
    stays crisp at every size, gold gradient like the artwork, letter-spaced, transparent around the letters."""
    from PIL import ImageFont
    k = 4
    W = width * k
    text = "MAXIMUS VPN"
    size = 200
    def measure(sz):
        f = ImageFont.truetype(FONT, sz)
        f.set_variation_by_name("Bold")
        track = sz * 0.08
        widths = [f.getlength(c) for c in text]
        return f, track, sum(widths) + track * (len(text) - 1), widths
    f, track, total, widths = measure(size)
    size = int(size * W * 0.96 / total)
    f, track, total, widths = measure(size)
    asc, desc = f.getmetrics()
    H = int((asc + desc) * 1.25)
    mask = Image.new("L", (W, H), 0)
    md = ImageDraw.Draw(mask)
    x = (W - total) / 2
    for c, cw in zip(text, widths):
        md.text((x, H * 0.08), c, font=f, fill=255)
        x += cw + track
    bbox = mask.getbbox()
    top, bottom = bbox[1], bbox[3]
    grad = Image.new("RGBA", (W, H))
    gp = ImageDraw.Draw(grad)
    stops = [(0.0, (255, 236, 170)), (0.45, GOLD_LIGHT), (0.62, GOLD), (1.0, (150, 104, 38))]
    for y in range(H):
        t = min(1.0, max(0.0, (y - top) / max(1, bottom - top)))
        for (a, ca), (b, cb) in zip(stops, stops[1:]):
            if a <= t <= b:
                u = (t - a) / (b - a)
                col = tuple(int(ca[i] + (cb[i] - ca[i]) * u) for i in range(3))
                break
        gp.line([(0, y), (W, y)], fill=col + (255,))
    letters = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    letters.paste(grad, (0, 0), mask)
    shadow = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    shadow.paste((0, 0, 0, 170), (0, 0), mask.filter(ImageFilter.GaussianBlur(k * 3)))
    out = Image.alpha_composite(shadow, letters)
    out = out.crop((0, max(0, top - k * 8), W, min(H, bottom + k * 8)))
    return out.resize((width, max(1, out.height // k)), Image.LANCZOS)


def soft_glow(w, h, cx, cy, r, col, alpha):
    """A radial glow that fades to fully transparent well inside the image, so it never shows an edge."""
    g = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    ImageDraw.Draw(g).ellipse([cx - r, cy - r, cx + r, cy + r], fill=col + (alpha,))
    return g.filter(ImageFilter.GaussianBlur(r / 2.2))


def space(w, h, seed=1, orbits=True, stars=True, glow_at=(0.85, 0.85)):
    """Dark space backdrop with stars and thin gold/cyan orbit lines (the brand reference look)."""
    rnd = random.Random(seed)
    img = Image.new("RGB", (w, h), BG)
    px = img.load()
    gx, gy = glow_at
    for y in range(h):
        for x in range(w):
            d = math.hypot(x / w - gx, y / h - gy)
            t = max(0.0, 1.0 - d / 0.9)
            px[x, y] = (int(BG[0] + 10 * t), int(BG[1] + 14 * t), int(BG[2] + 26 * t))
    over = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(over)
    if stars:
        for _ in range(int(w * h / 900)):
            x, y = rnd.randrange(w), rnd.randrange(h)
            a = rnd.randint(40, 150)
            r = 1 if rnd.random() < 0.9 else 2
            d.ellipse([x - r / 2, y - r / 2, x + r / 2, y + r / 2], fill=(200, 215, 255, a))
    if orbits:
        s = max(w, h)
        for (cx, cy, rx, ry, col, a, wd) in [
            (w * 1.05, h * 1.25, s * 0.95, s * 0.55, GOLD, 70, 2),
            (w * 1.10, h * 1.30, s * 1.15, s * 0.70, CYAN, 55, 2),
            (w * -0.2, h * 1.4, s * 0.9, s * 0.62, GOLD, 40, 1),
        ]:
            d.ellipse([cx - rx, cy - ry, cx + rx, cy + ry], outline=col + (a,), width=wd)
        for _ in range(6):
            x, y = rnd.randrange(w), rnd.randrange(h)
            col = CYAN if rnd.random() < 0.5 else GOLD
            glow = Image.new("RGBA", (w, h), (0, 0, 0, 0))
            ImageDraw.Draw(glow).ellipse([x - 6, y - 6, x + 6, y + 6], fill=col + (90,))
            over = Image.alpha_composite(over, glow.filter(ImageFilter.GaussianBlur(4)))
            d = ImageDraw.Draw(over)
            d.ellipse([x - 1.5, y - 1.5, x + 1.5, y + 1.5], fill=col + (230,))
    return Image.alpha_composite(img.convert("RGBA"), over)


def halo(img, cx, cy, r, col, alpha):
    g = Image.new("RGBA", img.size, (0, 0, 0, 0))
    ImageDraw.Draw(g).ellipse([cx - r, cy - r, cx + r, cy + r], fill=col + (alpha,))
    return Image.alpha_composite(img, g.filter(ImageFilter.GaussianBlur(r / 2.5)))


def side_content(w, h, text=True):
    """The Welcome/Finished art with a TRANSPARENT background: the emblem (already round, alpha outside the ring) with
    a soft glow, and the wordmark set as type. Inno draws it over the wizard's own background image, so there is no
    panel, box or seam (WizardImageBackColor=none)."""
    img = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    es = int(w * 0.80)
    cx, cy = w // 2, int(h * 0.40)
    img = Image.alpha_composite(img, soft_glow(w, h, cx, cy, int(es * 0.40), CYAN, 46))
    img = Image.alpha_composite(img, soft_glow(w, h, cx, cy, int(es * 0.34), GOLD, 40))
    img.alpha_composite(emblem(es), (cx - es // 2, cy - es // 2))
    if text:
        wm = wordmark(int(w * 0.88))
        img.alpha_composite(wm, ((w - wm.width) // 2, int(cy + es * 0.5 + h * 0.06)))
    return img


def side_panel(w, h):
    """Opaque panel for the MSI dialog bitmap (BMP, no transparency): brand space + the same transparent art."""
    img = space(w, h, seed=3, glow_at=(0.5, 0.38))
    return Image.alpha_composite(img, side_content(w, h))


def save_bmp(img, path):
    img.convert("RGB").save(path, format="BMP")


def main():
    os.makedirs(os.path.join(PKG, "wix"), exist_ok=True)
    os.makedirs(os.path.join(PKG, "inno"), exist_ok=True)
    os.makedirs(BRAND, exist_ok=True)

    # Multi-resolution icon (PNG-compressed 256 entry, BMP below; Windows picks per DPI).
    sizes = [16, 20, 24, 32, 40, 48, 64, 128, 256]
    icons = [emblem_icon(s) for s in sizes]
    icons[-1].save(os.path.join(PKG, "maximus.ico"), format="ICO", sizes=[(s, s) for s in sizes], append_images=icons[:-1])

    emblem_icon(256).save(os.path.join(BRAND, "app-icon.png"))
    emblem_icon(32).save(os.path.join(BRAND, "tray-icon.png"))
    # The sidebar/header mark: the round emblem with transparency (no square tile, no box).
    emblem(192).save(os.path.join(BRAND, "emblem.png"), optimize=True)

    # WixUI dialog (Welcome / Exit): dark brand panel on the left, light page where WiX draws its black text.
    dlg = Image.new("RGBA", (493, 312), IVORY + (255,))
    panel = side_panel(164, 312)
    dlg.alpha_composite(panel, (0, 0))
    d = ImageDraw.Draw(dlg)
    d.line([(164, 0), (164, 312)], fill=GOLD, width=2)
    d.line([(166, 0), (166, 312)], fill=CYAN + (120,), width=1)
    # faint gold filigree arcs in the bottom-right corner of the light page
    for i, a in enumerate([60, 40, 25]):
        r = 150 + i * 28
        d.arc([493 - r, 312 - r, 493 + r, 312 + r], 180, 270, fill=GOLD + (a,), width=1)
    save_bmp(dlg, os.path.join(PKG, "wix", "dialog.bmp"))

    # WixUI banner (inner pages): light strip for WiX's black title text, brand badge on the right.
    ban = Image.new("RGBA", (493, 58), IVORY + (255,))
    strip = space(140, 58, seed=5, orbits=False, glow_at=(0.7, 0.5))
    grad = Image.new("L", (140, 58), 0)
    gp = grad.load()
    for x in range(140):
        for y in range(58):
            gp[x, y] = int(255 * min(1.0, x / 60))
    strip.putalpha(grad)
    ban.alpha_composite(strip, (353, 0))
    badge = emblem(50)
    ban.alpha_composite(badge, (493 - 50 - 5, 3))
    d = ImageDraw.Draw(ban)
    d.line([(0, 56), (493, 56)], fill=GOLD, width=2)
    save_bmp(ban, os.path.join(PKG, "wix", "banner.bmp"))

    # Inno Setup (6.7+, WizardStyle=modern dark): full-window background at the three common DPI sizes,
    # the left image of the Welcome/Finished pages and the small top-right image.
    # Sizes from the Inno Setup 6.6+ tables (100/125/150/175/200/225/250 % DPI); Setup picks the closest.
    inno = os.path.join(PKG, "inno")
    for f in os.listdir(inno):
        if f.endswith(".png") and f.split("-")[0] in ("back", "wizard", "small"):
            os.remove(os.path.join(inno, f))
    for (w, h) in [(596, 432), (796, 576), (994, 720), (1193, 864), (1272, 922), (1471, 1066), (1630, 1148)]:
        bg = space(w, h, seed=11, glow_at=(0.92, 0.95))
        bg.convert("RGB").save(os.path.join(inno, f"back-{w}.png"), optimize=True)
    for (w, h) in [(202, 386), (269, 515), (336, 643), (403, 772), (430, 824), (498, 953), (534, 1022)]:
        side_content(w, h).save(os.path.join(inno, f"wizard-{w}.png"), optimize=True)
    for s in [58, 77, 97, 116, 124, 143, 159]:
        emblem(s).save(os.path.join(inno, f"small-{s}.png"), optimize=True)
    print("brand assets written")


if __name__ == "__main__":
    main()
