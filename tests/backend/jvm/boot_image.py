"""Publish a verified, JVM-only boot fixture as a self-contained Java archive."""

import os
from pathlib import Path
import re
import subprocess
import tempfile
from zipfile import ZIP_DEFLATED, ZipFile


def emit(java, output, classes, args, startup_flags, checked):
    output = output.absolute()
    if output.suffix != ".jar" or not output.parent.is_dir():
        raise ValueError("--bundle requires a .jar path in an existing directory")
    args = list(args)
    args[14] = "@tables"
    properties = dict(item[2:].split("=",1) for item in startup_flags if item.startswith("-D"))
    if ("hcrt.compilerRecords" not in properties or len(properties) != len(startup_flags) or
            properties.keys() - {"hcrt.compilerRecords", "hcrt.keyboardRecord", "hcrt.mouseRecord", "hcrt.kmain"}):
        raise ValueError("Missing or invalid compiled startup calls in standalone image")
    with tempfile.TemporaryDirectory(prefix=".aiwn-jvm-image-", dir=output.parent) as work:
        d = Path(work)
        staged = d / "boot.jar"
        with ZipFile(staged, "x", ZIP_DEFLATED) as jar:
            jar.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMain-Class: HcrtImageMain\r\n\r\n")
            jar.writestr("boot/arguments", "\n".join(args))
            jar.writestr("boot/compiler-records", properties["hcrt.compilerRecords"])
            if "hcrt.keyboardRecord" in properties:
                jar.writestr("boot/keyboard-record", properties["hcrt.keyboardRecord"])
            if "hcrt.mouseRecord" in properties:
                jar.writestr("boot/mouse-record", properties["hcrt.mouseRecord"])
            if properties.get("hcrt.kmain") == "true":
                jar.writestr("boot/kmain", "true")
            jar.write(classes / "tables.txt", "boot/tables.txt")
            for cls in sorted(classes.rglob("*.class")):
                jar.write(cls, str(cls.relative_to(classes)))
        # The archive must run from an empty directory with no native binary
        # on PATH, no lookup of the project sources and native access denied.
        sandbox = d / "run"
        sandbox.mkdir()
        run = subprocess.run([java, "--illegal-native-access=deny", "-Xverify:all", "-jar", staged],
                             cwd=sandbox, env={"PATH": "", "LC_ALL": "C"},
                             check=True, timeout=60, text=True, capture_output=True)
        proof = r"^(?:boot-(?:def|cmp|misc|key|keyboard|mouse|mouse-sdl|kmain)|task-(?:second|yield|spawn)|JVM HCRT initializers:) [^\r\n]+$"
        if re.findall(proof, run.stdout, re.M) != re.findall(proof, checked, re.M):
            raise ValueError("Standalone boot differs from the checked JVM transcript")
        os.link(staged, output)
    print(f"Standalone JVM boot image verified with native access denied: {output} ({output.stat().st_size} bytes)")
