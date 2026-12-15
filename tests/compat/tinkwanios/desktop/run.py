#!/usr/bin/env python3
"""Stage and exercise Tinkwanios-specific HolyC on a fresh native T: drive."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
PIN = "bbdf1b8c97066ffe209e8e0a47f75a27dbf5f9a1"
ASSETS = ("Adam", "Apps", "Community", "Demo", "Doc", "God", "Misc", "TinkwaniosHelp",
          "MakeHome.HC")


def verify_upstream(path):
    head = subprocess.check_output(["git", "-C", path, "rev-parse", "HEAD"], text=True).strip()
    if head != PIN or subprocess.check_output(
        ["git", "-C", path, "status", "--porcelain", "--untracked-files=no"]
    ).strip():
        raise SystemExit(f"Tinkwanios assets must come from the clean pinned revision {PIN}")
    # Do not silently use a different upstream script than the one in Aiwnios.
    if (path / "Misc/OSTestSuite.HC").read_bytes() != (HERE.parent / "OSTestSuite.HC").read_bytes():
        raise SystemExit("OSTestSuite.HC differs from the vendored fixture")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", required=True, type=lambda s: Path(s).resolve(strict=True))
    parser.add_argument("--boot", required=True, type=Path, help="directory with the native HCRT2.BIN/DBG images")
    parser.add_argument("--upstream", type=Path, help="existing clean pinned Tinkwanios checkout")
    parser.add_argument("--out", type=Path, help="parent directory for the new drive and log")
    parser.add_argument("--video", default="dummy", help="use x11 under Xvfb for graphical execution")
    parser.add_argument("--timeout", type=int, default=30)
    args = parser.parse_args()
    if args.upstream:
        verify_upstream(args.upstream)
    out = Path(tempfile.mkdtemp(prefix="tinkwanios-desktop.", dir=args.out))
    drive = out / "drive"
    drive.mkdir()
    for name in ("HCRT2.BIN", "HCRT2.DBG.Z"):
        shutil.copyfile(args.boot / name, drive / name)
    # Copy files to isolate all guest writes from the input trees.
    for name in ("Src", "God", "Doc"):
        shutil.copytree(ROOT / name, drive / name)
    if args.upstream:
        for name in ASSETS:
            p = args.upstream / name
            if p.is_dir():
                shutil.copytree(p, drive / name, dirs_exist_ok=True)
            elif p.is_file():
                shutil.copyfile(p, drive / name)
    compat = drive / "TinkwaniosCompat"
    compat.mkdir()
    for source in HERE.glob("*.HC"):
        shutil.copyfile(source, compat / source.name)

    load = 'AdamFile("T:/TinkwaniosCompat/Load.HC",FALSE);\n'
    if args.upstream:
        body = '#include "T:/Misc/OSTestSuite.HC";\n"TINK_DESKTOP_COMPLETE\\n";\n'
        expected = b"TINK_DESKTOP_COMPLETE"
    else:
        (drive / "Unpacked.txt").write_text("plain\n")
        # No decompression is performed by the file-existence checks.
        (drive / "Packed.txt.Z").write_text("filename fixture\n")
        body = '#include "T:/TinkwaniosCompat/Smoke.HC";\n'
        expected = b"TINK_DESKTOP_COMPAT_PASS"
    (drive / "RunTinkwanios.HC").write_text(load + body + "ExitAiwnios(0);\n")
    env = dict(os.environ, SDL_VIDEODRIVER=args.video, SDL_RENDER_DRIVER="software",
               SDL_AUDIODRIVER="dummy", LC_ALL="C")
    log = out / "run.log"
    print(f"Tinkwanios drive and log: {out}", flush=True)
    try:
        with log.open("wb") as stream:
            result = subprocess.run([args.binary, "-dc", "-t", ".", "RunTinkwanios.HC"],
                                    cwd=drive, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                    timeout=args.timeout)
    except subprocess.TimeoutExpired:
        print(f"Tinkwanios did not complete in {args.timeout}s")
        return 1
    data = log.read_bytes()
    print(data.decode("latin1"), end="")
    return int(result.returncode != 0 or b"ERROR:" in data or expected not in data.splitlines())


if __name__ == "__main__":
    raise SystemExit(main())
