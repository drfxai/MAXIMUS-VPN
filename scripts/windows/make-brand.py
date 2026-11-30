#!/usr/bin/env python3
"""Windows brand assets, made from the Android app's own artwork (single source of truth):

  app/src/main/res/drawable/ic_maximus_logo.jpg        the launcher artwork (helmet + wordmark)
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
LOGO = os.path.join(RES, "drawable", "ic_maximus_logo.jpg")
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


def rounded_mask(size, radius_frac):
    k = 4
    m = Image.new("L", (size * k, size * k), 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, size * k - 1, size * k - 1], radius=int(size * k * radius_frac), fill=255)
    return m.resize((size, size), Image.LANCZOS)


def launcher_icon(size):
    """The Android legacy launcher look: the full artwork in a rounded square (>= 64 px), or the helmet alone below
    that, where the wordmark would be unreadable."""
    src = Image.open(LOGO).convert("RGB")
    if size <= 48:
        src = src.crop((150, 0, 950, 800))
    img = src.resize((size, size), Image.LANCZOS)
    if size <= 32:
        img = ImageEnhance.Sharpness(img).enhance(1.6)
        img = ImageEnhance.Contrast(img).enhance(1.15)
    out = img.convert("RGBA")
    out.putalpha(rounded_mask(size, 0.22 if size >= 64 else 0.2))
    return out


def emblem(size):
    e = Image.open(EMBLEM).convert("RGBA")
    return e.resize((size, size), Image.LANCZOS)


def wordmark(width):
    """The gold MAXIMUS VPN lettering, cut from the launcher artwork, with its dark backdrop kept."""
    src = Image.open(LOGO).convert("RGB")
    w = src.crop((20, 770, 1004, 905))
    h = int(w.height * width / w.width)
    return w.resize((width, h), Image.LANCZOS)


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


def side_panel(w, h):
    """Tall dark panel: emblem with a cyan/gold halo above the gold wordmark."""
    img = space(w, h, seed=3, glow_at=(0.5, 0.38))
    es = int(w * 0.86)
    cx, cy = w // 2, int(h * 0.38)
    img = halo(img, cx, cy, int(es * 0.55), CYAN, 60)
    img = halo(img, cx, cy, int(es * 0.45), GOLD, 50)
    e = emblem(es)
    img.alpha_composite(e, (cx - es // 2, cy - es // 2))
    wm = wordmark(int(w * 0.9)).convert("RGBA")
    # fade the wordmark's rectangular backdrop into the panel
    mask = Image.new("L", wm.size, 0)
    md = ImageDraw.Draw(mask)
    md.rounded_rectangle([0, 0, wm.width - 1, wm.height - 1], radius=wm.height // 2, fill=255)
    mask = mask.filter(ImageFilter.GaussianBlur(wm.height / 6))
    wm.putalpha(mask)
    img.alpha_composite(wm, ((w - wm.width) // 2, int(h * 0.70)))
    return img


def save_bmp(img, path):
    img.convert("RGB").save(path, format="BMP")


def main():
    os.makedirs(os.path.join(PKG, "wix"), exist_ok=True)
    os.makedirs(os.path.join(PKG, "inno"), exist_ok=True)
    os.makedirs(BRAND, exist_ok=True)

    # Multi-resolution icon (PNG-compressed 256 entry, BMP below; Windows picks per DPI).
    sizes = [16, 20, 24, 32, 40, 48, 64, 128, 256]
    icons = [launcher_icon(s) for s in sizes]
    icons[-1].save(os.path.join(PKG, "maximus.ico"), format="ICO", sizes=[(s, s) for s in sizes], append_images=icons[:-1])

    launcher_icon(256).save(os.path.join(BRAND, "app-icon.png"))
    launcher_icon(32).save(os.path.join(BRAND, "tray-icon.png"))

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
    badge = launcher_icon(48)
    ban.alpha_composite(badge, (493 - 48 - 6, 5))
    d = ImageDraw.Draw(ban)
    d.line([(0, 56), (493, 56)], fill=GOLD, width=2)
    save_bmp(ban, os.path.join(PKG, "wix", "banner.bmp"))

    # Inno Setup (6.7+, WizardStyle=modern dark): full-window background at the three common DPI sizes,
    # the left image of the Welcome/Finished pages and the small top-right image.
    for (w, h) in [(596, 432), (994, 720), (1272, 922)]:
        bg = space(w, h, seed=11, glow_at=(0.92, 0.95))
        bg.convert("RGB").save(os.path.join(PKG, "inno", f"back-{w}.png"), optimize=True)
    for scale, (w, h) in [(100, (164, 314)), (150, (246, 471)), (200, (328, 628)), (250, (410, 785))]:
        side_panel(w, h).convert("RGB").save(os.path.join(PKG, "inno", f"wizard-{scale}.png"), optimize=True)
    for scale, s in [(100, 58), (150, 87), (200, 116), (250, 145)]:
        e = emblem(s)
        e.save(os.path.join(PKG, "inno", f"small-{scale}.png"))
    print("brand assets written")


if __name__ == "__main__":
    main()
