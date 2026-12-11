"""Generate and package the optional single-command JVM prompt after KMain."""

import shutil
from pathlib import Path
from loop import probe as compiler

SMOKE_COMMAND = "21*2+9;\n"
SMOKE_PROOF = "boot-prompt 51"
RESOURCES = ("expression-argc.bin", "prompt-bitmap.bin")
CLASSES = {
    "HolyCLex", "HolyCLoop", "AirWordClass", "PromptHost", "LoopHost",
    "LoopUnavailable", "LexUnavailable", "HolyCLexHost", "CirLoopLowering", "CirWordLowering",
}


def resources(root):
    yield from (root / name for name in RESOURCES)
    yield from sorted((root / "lex-tables").glob("*.bin"))


def prepare(binary, root, out, air, jdk):
    work = root / "jvm-command-classes"
    work.mkdir(exist_ok=True)
    compiler.AIR_ROOT = air
    compiler.build(work, binary, root, jdk, prompt=True)
    classes = [path for path in work.rglob("*.class")
               if path.stem.split("$", 1)[0] in CLASSES]
    if {path.stem.split("$", 1)[0] for path in classes} != CLASSES:
        raise ValueError("Incomplete JVM prompt class set")
    for path in (*classes, *resources(work)):
        dest = out / path.relative_to(work)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, dest)
