"""Apply the staged main app's launcher letter to a freshly checked out plugin."""
from pathlib import Path
import shutil
import sys

MAIN = Path(__file__).resolve().parents[1] / "app/src/main/res"
LETTER = '''    <path android:fillColor="@color/launcher_letter"
        android:pathData="@string/launcher_letter_path" />'''


def add_to_vector(path):
    xml = path.read_text()
    if xml.count("</vector>") != 1 or 'android:viewportWidth="108"' not in xml:
        raise ValueError(f"Unexpected launcher vector: {path}")
    path.write_text(xml.replace("</vector>", LETTER + "\n</vector>"))


def overlay(res, stem, letter):
    # Preserve the original bitmap at every density and layer the vector on top.
    images = list(res.glob(f"mipmap-*/{stem}.png"))
    if not images:
        raise ValueError(f"Missing launcher bitmaps: {stem}")
    for image in images:
        image.rename(image.with_name(stem + "_base.png"))
    layers = res / "mipmap-anydpi-v24"
    layers.mkdir(exist_ok=True)
    (layers / (stem + ".xml")).write_text(f'''<layer-list xmlns:android="http://schemas.android.com/apk/res/android">
    <item android:drawable="@mipmap/{stem}_base" />
    <item android:drawable="@drawable/{letter}" />
</layer-list>
''')


def apply(plugin, name):
    module = "lorie" if name == "x11" else "app"
    res = plugin / module / "src/main/res"
    drawable = res / "drawable"
    drawable.mkdir(exist_ok=True)
    shutil.copy(MAIN / "values/launcher_letter.xml", res / "values")
    if name not in ("gui", "x11"):
        add_to_vector(drawable / "ic_launcher.xml")
        add_to_vector(drawable / "ic_foreground.xml")
        return

    shutil.copy(MAIN / "drawable/ic_launcher_letter.xml", drawable)
    stem = "lorie_ic_launcher" if name == "x11" else "ic_launcher"
    for ending in ("", "_round"):
        overlay(res, stem + ending, "ic_launcher_letter")
    if name == "gui":
        add_to_vector(drawable / "ic_launcher_foreground.xml")
    else:
        (drawable / "ic_adaptive_letter.xml").write_text(f'''<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp"
    android:viewportWidth="108" android:viewportHeight="108">
{LETTER}
</vector>
''')
        for ending in ("_foreground", "_monochrome"):
            overlay(res, stem + ending, "ic_adaptive_letter")


if __name__ == "__main__":
    apply(Path(sys.argv[1]), sys.argv[2])
