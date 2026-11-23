"""Make the app icon and the launcher's logo from tools/apk/icon/logo.png.

usage: python make_icon.py [preview.png]

Writes tools/apk/res/ (copied into the APK's resources by build_apk.sh):
  drawable-nodpi/ic_launcher_fg.png  adaptive icon foreground, 108 dp at 4x (432 px)
  drawable-nodpi/logo.png            the logo shown at the top of the launcher
  mipmap-anydpi-v26/ic_launcher.xml  the adaptive icon (background colour + foreground)
  values/ic_launcher_colors.xml      the background colour

The logo is scaled so its farthest visible pixel sits inside the 72 dp a launcher shows of the
108 dp icon, whatever the mask shape (a circle is the tightest). With a second argument, also
writes a preview of the icon under a circular mask.
"""
import math
import os
import sys

from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "icon", "logo.png")
RES = os.path.join(HERE, "res")
BG = "#1B1714"          # warm near-black, the launcher's background family
FG_PX = 432             # 108 dp at xxxhdpi
VISIBLE_RADIUS_DP = 35  # inside the 36 dp radius a circular mask shows


def content(im):
    """The logo cropped to its visible pixels, and the radius (px) of its farthest one from the centre."""
    alpha = im.getchannel("A").point(lambda a: 255 if a > 40 else 0)
    box = alpha.getbbox()
    im, alpha = im.crop(box), alpha.crop(box)
    cx, cy = im.width / 2, im.height / 2
    px = alpha.load()
    far = 0.0
    for y in range(0, im.height, 2):
        for x in range(0, im.width, 2):
            if px[x, y]:
                far = max(far, math.hypot(x - cx, y - cy))
    return im, far


def main():
    logo = Image.open(SRC).convert("RGBA")
    cropped, far = content(logo)

    scale = VISIBLE_RADIUS_DP * (FG_PX / 108) / far
    w, h = round(cropped.width * scale), round(cropped.height * scale)
    fg = Image.new("RGBA", (FG_PX, FG_PX), (0, 0, 0, 0))
    fg.alpha_composite(cropped.resize((w, h), Image.LANCZOS), ((FG_PX - w) // 2, (FG_PX - h) // 2))

    os.makedirs(os.path.join(RES, "drawable-nodpi"), exist_ok=True)
    os.makedirs(os.path.join(RES, "mipmap-anydpi-v26"), exist_ok=True)
    os.makedirs(os.path.join(RES, "values"), exist_ok=True)
    fg.save(os.path.join(RES, "drawable-nodpi", "ic_launcher_fg.png"), optimize=True)

    side = 640
    s = side / max(cropped.size)
    cropped.resize((round(cropped.width * s), round(cropped.height * s)), Image.LANCZOS).save(
        os.path.join(RES, "drawable-nodpi", "logo.png"), optimize=True)

    with open(os.path.join(RES, "mipmap-anydpi-v26", "ic_launcher.xml"), "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <background android:drawable="@color/ic_launcher_bg" />\n'
                '    <foreground android:drawable="@drawable/ic_launcher_fg" />\n'
                '</adaptive-icon>\n')
    with open(os.path.join(RES, "values", "ic_launcher_colors.xml"), "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
                f'    <color name="ic_launcher_bg">{BG}</color>\n</resources>\n')

    if len(sys.argv) > 1:
        # What a circular-mask launcher shows: the centre 72 dp, clipped to a circle.
        view = round(FG_PX * 72 / 108)
        off = (FG_PX - view) // 2
        full = Image.new("RGBA", (FG_PX, FG_PX), BG)
        full.alpha_composite(fg)
        full = full.crop((off, off, off + view, off + view))
        mask = Image.new("L", full.size, 0)
        ImageDraw.Draw(mask).ellipse((0, 0, view - 1, view - 1), fill=255)
        out = Image.new("RGBA", full.size, (255, 255, 255, 255))
        out.paste(full, (0, 0), mask)
        out.save(sys.argv[1])
    print(f"logo {logo.size} -> content {cropped.size}, far {far:.0f}px, foreground scale {scale:.3f}")


if __name__ == "__main__":
    main()
