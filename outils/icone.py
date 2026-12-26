"""Dessine l'icône PACAM (Android et iPhone)."""
import cairocffi as c, math, os, sys
R = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")


def art(size, bg, scale=1.0):
    s = c.ImageSurface(c.FORMAT_ARGB32 if not bg else c.FORMAT_RGB24, size, size)
    x = c.Context(s)
    x.scale(size / 100, size / 100)
    if bg:
        x.set_source_rgb(.063, .071, .078); x.paint()
    x.translate(50, 50); x.scale(scale, scale); x.translate(-50, -50)
    # Un « P » dont la boucle est un objectif
    x.set_source_rgb(1, .69, 0)
    x.arc(55, 42, 26, 0, 2 * math.pi); x.fill()
    x.rectangle(29, 42, 13, 44); x.fill()
    x.set_source_rgb(.063, .071, .078); x.arc(55, 42, 16, 0, 2 * math.pi); x.fill()
    x.set_source_rgb(.957, .945, .918); x.arc(55, 42, 9, 0, 2 * math.pi); x.fill()
    x.set_source_rgb(.063, .071, .078); x.arc(58, 39, 3, 0, 2 * math.pi); x.fill()
    return s


for d, n in (("xhdpi", 96), ("xxhdpi", 144), ("xxxhdpi", 192)):
    p = f"{R}/android/res/mipmap-{d}"; os.makedirs(p, exist_ok=True)
    art(n, True, .82).write_to_png(p + "/ic_launcher.png")
    art(n * 9 // 4, False, .56).write_to_png(p + "/ic_front.png")
p = f"{R}/ios/PACAM/Assets.xcassets/AppIcon.appiconset"; os.makedirs(p, exist_ok=True)
art(1024, True, .82).write_to_png(p + "/icon.png")
