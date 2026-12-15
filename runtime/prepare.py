"""Materialize pinned sources under build/ without importing any local working tree."""
from pathlib import Path
import json
import os
import shutil
import subprocess as sp
import tempfile

HERE = Path(__file__).resolve().parent
BUILD = HERE.parent / "build"
PINS = json.loads((HERE / "sources.json").read_text())
# The shared engine only uses the Doom definitions and engine support archive.
# Exclude the upstream IWAD-picker graphics, example WADs and unrelated games.
ENGINE = ["source", "acsvm", "libpng", "snes_spc", "zlib", "base/*.edf",
          "base/doom/eternity.pke", ":(exclude)base/heretic", "CMakeLists.txt",
          "AUTHORS", "AUTHORS-AutoDoom", "COPYING", "COPYING-EE"]


def checkout(name, project, revision, dest):
    cache = os.environ.get("DOOM_SOURCE_CACHE")
    if cache:
        repo = Path(cache).resolve() / name
    else:
        repo = BUILD / "git" / project.split("/")[-1]
        if not repo.exists():
            sp.run(["git", "init", "--quiet", "--bare", repo], check=True)
        if sp.run(["git", "-C", repo, "cat-file", "-e", revision],
                  stderr=sp.DEVNULL).returncode:
            sp.run(["git", "-C", repo, "fetch", "--no-tags", "--depth=1",
                    "https://github.com/" + project + ".git", revision], check=True)
    git = ["git", "-C", repo]
    if sp.check_output(git + ["rev-parse", "--verify", revision + "^{commit}"],
                       text=True).strip() != revision:
        raise ValueError("Unexpected revision for " + project)
    print(project, revision, flush=True)
    dest.mkdir(parents=True, exist_ok=True)
    paths = ENGINE if name == "autodoom" else []
    with sp.Popen(git + ["archive", revision, "--", *paths], stdout=sp.PIPE) as archive:
        sp.run(["tar", "-x", "-C", dest], stdin=archive.stdout, check=True)
        if archive.wait():
            raise RuntimeError("Archive failed for " + project)


def prepare():
    BUILD.mkdir(exist_ok=True)
    engine = BUILD / "engine"
    overlays = [file for d in ("vendor", "src") for file in sorted((HERE / d).rglob("*"))
                if file.is_file()]
    inputs = {"sources": PINS, "files": [str(f.relative_to(HERE)) for f in overlays]}
    if not engine.exists():
        stage = Path(tempfile.mkdtemp(prefix="sources-", dir=BUILD))
        for name, (project, rev) in PINS.items():
            checkout(name, project, rev, stage / "vendor" / name)
        (stage / "inputs.json").write_text(json.dumps(inputs))
        stage.rename(engine)
    elif json.loads((engine / "inputs.json").read_text()) != inputs:
        raise SystemExit("Source list changed. Move build/ aside and run again.")
    for src in overlays:
        dst = engine / src.relative_to(HERE)
        dst.parent.mkdir(parents=True, exist_ok=True)
        if not dst.is_file() or src.read_bytes() != dst.read_bytes():
            shutil.copyfile(src, dst)
    print("Prepared engine sources in", engine)


if __name__ == "__main__":
    prepare()
