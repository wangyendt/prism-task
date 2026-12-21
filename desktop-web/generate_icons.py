"""Generate native icons from the Android ic_prism geometry, without a GUI."""
from pathlib import Path

from PIL import Image, ImageDraw

ASSETS = Path(__file__).resolve().parent / "assets"


def main():
    ASSETS.mkdir(exist_ok=True)
    size = 2048
    image = Image.new("RGBA", (size, size))
    draw = ImageDraw.Draw(image)
    scale = size / 108
    draw.rounded_rectangle((0, 0, size-1, size-1), radius=round(23*scale), fill="#101F2B")
    for color, points in (
        ("#8DE2D5", [(54, 19), (84, 72), (54, 89), (24, 72)]),
        ("#EDB5A1", [(54, 19), (54, 89), (84, 72)]),
        ("#244357", [(54, 38), (38, 66), (54, 76), (70, 66)]),
    ):
        draw.polygon([(round(x*scale), round(y*scale)) for x, y in points], fill=color)
    image.resize((512, 512), Image.Resampling.LANCZOS).save(ASSETS/"prism-task.png")
    image.resize((256, 256), Image.Resampling.LANCZOS).save(
        ASSETS/"prism-task.ico", sizes=[(n,n) for n in (16,24,32,48,64,128,256)])
    image.resize((1024, 1024), Image.Resampling.LANCZOS).save(ASSETS/"prism-task.icns")


if __name__ == "__main__":
    main()
