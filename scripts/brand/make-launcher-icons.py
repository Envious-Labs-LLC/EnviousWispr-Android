#!/usr/bin/env python3
"""Draw the raster launcher pictures and the Play icon from scripts/brand/launcher-lips.svg.

    python3 scripts/brand/make-launcher-icons.py

Needs rsvg-convert and Pillow. Each picture keeps its own size, mode and alpha channel: the alpha of the
file on disk IS the tile shape, so only the colours are redrawn and a second run writes the same files.
The one-colour icon (res/drawable/ic_launcher_monochrome.xml) is a vector and is not written here.
"""

import io
import pathlib
import subprocess
import xml.etree.ElementTree as ET

from PIL import Image

ROOT = pathlib.Path(__file__).resolve().parents[2]
SOURCE = pathlib.Path(__file__).with_name("launcher-lips.svg")
RES = ROOT / "app/src/main/res"
SVG = "http://www.w3.org/2000/svg"

# Where the lips sit in each family of pictures, as fractions of the picture's width: one drawing unit,
# then the x and y of the lips' centre, which is (127, 132.195) in the drawing.
CENTRE = (127.0, 132.195)
PLAY = (0.004219, 0.4951, 0.5176)
MIPMAP = (0.003894, 0.4948, 0.5156)
FOREGROUND = (0.002809, 0.4977, 0.5116)


def targets():
    yield ROOT / "docs/play-listing/graphics/app-icon-512.png", PLAY
    yield RES / "drawable-xxxhdpi/ic_launcher_foreground.png", FOREGROUND
    for path in sorted(RES.glob("mipmap-*/ic_launcher*.png")):
        yield path, MIPMAP


def drawing(size, box, placement):
    """The source drawing laid out for a picture: ground over the tile's box, lips at their place."""
    unit, cx, cy = placement
    tree = ET.parse(SOURCE)
    root = tree.getroot()
    root.set("viewBox", f"0 0 {size} {size}")
    root.set("width", str(size))
    root.set("height", str(size))
    parts = {node.get("id"): node for node in root.findall(f"{{{SVG}}}g")}
    left, top, right, bottom = box
    parts["ground"].set(
        "transform", f"translate({left},{top}) scale({(right - left) / 256},{(bottom - top) / 256})"
    )
    lips = parts["lips"]
    scale = unit * size
    place = f"translate({cx * size},{cy * size}) scale({scale}) translate({-CENTRE[0]},{-CENTRE[1]})"
    lips.set("transform", f"{place} {lips.get('transform')}")
    return ET.tostring(root)


def render(path, placement):
    old = Image.open(path)
    mode, size = old.mode, old.width
    if old.height != size or mode not in ("RGB", "RGBA"):
        raise SystemExit(f"{path}: expected a square RGB or RGBA picture, found {old.size} {mode}")
    alpha = old.getchannel("A") if mode == "RGBA" else None
    box = alpha.getbbox() if alpha else (0, 0, size, size)
    png = subprocess.run(
        ["rsvg-convert"], input=drawing(size, box, placement), stdout=subprocess.PIPE, check=True
    ).stdout
    new = Image.open(io.BytesIO(png)).convert("RGB")
    if alpha:
        # Fully transparent pixels stay black, as in the pictures this replaces.
        new = Image.composite(new, Image.new("RGB", new.size), alpha.point(lambda a: 255 if a else 0))
        new.putalpha(alpha)
    new.save(path, optimize=True)
    print(f"{path.relative_to(ROOT)}  {size}x{size} {mode}")


if __name__ == "__main__":
    ET.register_namespace("", SVG)
    for target in targets():
        render(*target)
