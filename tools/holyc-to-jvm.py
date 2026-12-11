#!/usr/bin/env python3
"""Export a HolyC function through AIR as a public static Java method."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("aiwnios", type=Path, help="native AIR-capable Aiwnios binary")
    parser.add_argument("boot_dir", type=Path, help="matching self-hosted HCRT and boot files")
    parser.add_argument("source", type=Path, help="standalone HolyC source")
    parser.add_argument("function", help="HolyC function and resulting Java method name")
    parser.add_argument("output", type=Path, help="new .class file (basename is the class name)")
    parser.add_argument("--unsafe", action="store_true",
                        help="allow native pointers and scalar memory access; requires NativeMemory")
    args = parser.parse_args()
    output = args.output.absolute()
    if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", args.function):
        parser.error("function must be a HolyC identifier")
    if output.suffix != ".class" or not re.fullmatch(r"[A-Za-z_$][A-Za-z0-9_$]*", output.stem):
        parser.error("output must be ClassName.class")
    if output.exists() or output.is_symlink():
        parser.error(f"output already exists: {output}")
    if not output.parent.is_dir():
        parser.error(f"output directory does not exist: {output.parent}")

    binary = args.aiwnios.resolve(strict=True)
    env = dict(os.environ, SDL_AUDIODRIVER="dummy", SDL_VIDEODRIVER="dummy",
               AIWN_BLOCK_BACKEND="1", AIWN_BLOCK_STRICT="1",
               AIWN_CIR_LEGACY_OPT="0", AIWN_CIR_TYPED_LOCALS="1",
               AIWN_CIR_VALUE_ARGS="1")
    env.pop("AIWN_BOOT_OVERRIDE", None)
    with tempfile.TemporaryDirectory(prefix="holyc-jvm-") as name:
        work = Path(name)
        for file in ("Src", "Doc", "God", "HCRT2.BIN", "HCRT2.DBG.Z"):
            (work / file).symlink_to((args.boot_dir / file).resolve(strict=True))
        (work / "Input.HC").write_bytes(args.source.read_bytes())
        (work / "Module.HC").write_text('#include "Src/KernelA.HH"\n#include "Input.HC"\n')
        (work / "Export.HC").write_text('Cmp("Module.HC",NULL,NULL);\nExitAiwnios(0);\n')
        staged = work / "Export.class"
        env.update(AIWN_AIR_JVM_FUNCTION=args.function, AIWN_AIR_JVM_CLASS=output.stem,
                   AIWN_AIR_JVM_OUTPUT=str(staged), AIWN_AIR_JVM_UNSAFE=str(int(args.unsafe)))
        try:
            result = subprocess.run([binary, "-F", "-dc", "Export.HC"], env=env, cwd=work,
                                    stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, timeout=30)
        except subprocess.TimeoutExpired as exc:
            raise SystemExit("Aiwnios timed out compiling HolyC") from exc
        log = result.stdout.decode(errors="replace")
        if result.returncode or not re.search(r"^Errs:0\b", log, re.M):
            raise SystemExit(f"Aiwnios failed to compile source:\n{log[-3000:]}")
        if not staged.is_file():
            diagnostic = next((line for line in log.splitlines() if line.startswith("air-jvm: ")), None)
            raise SystemExit(diagnostic or f"HolyC function not exported: {args.function}")
        data = staged.read_bytes()
        if not data.startswith(bytes.fromhex("cafebabe")):
            raise SystemExit("AIR did not produce a valid classfile header")
        # Publish only a complete file and don't clobber any destination
        # created while the compiler was running.
        with tempfile.TemporaryDirectory(prefix=".holyc-jvm-", dir=output.parent) as dest:
            ready = Path(dest) / "ready.class"
            ready.write_bytes(data)
            os.link(ready, output)
    print(f"{output}: {output.stem}.{args.function} ({len(data)} bytes)")


if __name__ == "__main__":
    try:
        main()
    except OSError as exc:
        raise SystemExit(str(exc)) from exc
