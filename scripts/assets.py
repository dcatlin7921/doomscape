"""Stage only the resources the Android wallpaper uses, excluding game data."""
from pathlib import Path
from zipfile import ZipFile
import shutil
import sys

root = Path(__file__).resolve().parents[1]
assets = root / "android/app/src/main/assets"
base = root / "build/engine/vendor/autodoom/base"
dest = Path(sys.argv[1])
scenes = ("dawn_at_the_motel.jpg", "empty_chair.jpg", "floor_model.png",
          "late_night_attic.jpg", "midnight_repair_bench.jpg", "rain_on_glass.jpg")


def copy(src, name):
    if src.is_symlink() or src.read_bytes()[:4] in (b"IWAD", b"PWAD"):
        raise ValueError(f"Unexpected input {src}")
    target = dest / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(src, target)


for scene in scenes:
    copy(assets / "wallpaper-scenes" / scene, "wallpaper-scenes/" + scene)
for notice in sorted((assets / "legal").glob("*.txt")):
    if notice.name == "COPYING-adlmidi.txt":
        continue  # Only the shared desktop runtime uses the music decoder.
    copy(notice, "legal/" + notice.name)
for notice in sorted((root / "licenses").iterdir()):
    if notice.name == "LICENSE-libADLMIDI.txt":
        continue
    copy(notice, "legal/" + notice.name)
for source in [*base.glob("*.edf"), *(base / "doom").glob("*.edf")]:
    copy(source, Path("base") / source.relative_to(base))

# Eternity supplies interface resources. Leave the desktop start map out.
with ZipFile(base / "doom/eternity.pke") as src, ZipFile(dest / "base/doom/eternity.pke", "x") as out:
    for entry in src.infolist():
        if entry.filename.casefold().endswith(".wad"):
            continue
        data = src.read(entry)
        if data[:4] in (b"IWAD", b"PWAD"):
            raise ValueError(entry.filename)
        out.writestr(entry, data)
