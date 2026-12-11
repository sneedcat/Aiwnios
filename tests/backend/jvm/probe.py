#!/usr/bin/env python3
"""Build a native x64 HCRT, identify its actual first IET_MAIN records, and run their AIR on Java."""
import argparse
from bisect import bisect_right
from collections import Counter
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
HDR = struct.Struct("<4x4sqqq")
PREFIX = [("sys_os_version", 0), ("target_fps", 0)] + [("cnts", i * 8) for i in range(9)]

def inventory(file):
    image = file.read_bytes()
    signature, _, pos, size = HDR.unpack_from(image)
    if signature != b"X86\0" or size != len(image) or not HDR.size <= pos < size:
        raise ValueError("This probe needs a native x64 HCRT2.BIN (not a WASM image)")
    end_code = pos - HDR.size
    mains, exports, relocs, last_name = [], [], [], None
    counts = Counter()

    def take(fmt):
        nonlocal pos
        value, = struct.unpack_from(fmt, image, pos)
        pos += struct.calcsize(fmt)
        return value

    def skip(n):
        nonlocal pos
        if n < 0 or n > size - pos:
            raise ValueError("truncated HCRT heap or relocation record")
        pos += n

    while True:
        kind = take("<B")
        if kind == 0:
            break
        value = take("<I")
        counts[kind] += 1
        addend = take("<i") if 2 <= kind <= 12 else 0
        nul = image.index(0, pos)
        name = image[pos:nul].decode("ascii")
        pos = nul+1
        if 2 <= kind <= 14 or kind in (26, 27):
            last_name = name or last_name
            if not last_name or value >= end_code:
                raise ValueError("bad x64 HCRT symbol reference")
            relocs.append((value, last_name, addend, kind))
            continue
        last_name = None
        if kind == 25:
            if value >= end_code:
                raise ValueError("entry outside code")
            mains.append(value)
        elif 16 <= kind <= 19:
            exports.append((value, name))
        elif kind == 20:
            skip(value*4)
        elif kind in (23, 24):
            skip(take("<Q") + value*8)
        elif kind in (21, 22):
            skip(4 + value*8)
        else:
            raise ValueError(f"unknown x64 HCRT record {kind}")
    if len(mains) < len(PREFIX)+4:
        raise ValueError("not a full HCRT startup image")
    boundaries = sorted(set(mains) | {v for v, _ in exports} | {end_code})
    first = []
    for entry in mains[:len(PREFIX)+4]:
        end = boundaries[bisect_right(boundaries, entry)]
        first.append((entry, sorted((n, o, k) for site,n,o,k in relocs if entry <= site < end)))
    return counts, len(exports), len({n for _,n,_,_ in relocs}), len(relocs), first

def validate(data):
    first = data[-1]
    for (entry, refs), (name, off) in zip(first, PREFIX):
        if refs != [(name, off, 11)]:
            raise ValueError(f"startup layout changed at {entry:#x}: {refs!r}")
    # Never skip a record when extending the ordered prefix.
    if first[11][1] != [("SetGs",0,11), ("cpu_structs",0,11)]:
        raise ValueError(f"unexpected twelfth initializer: {first[11]}")
    if first[12][1] != [("__CAlloc",0,11), ("aiwnios_boot_task",0,11)]:
        raise ValueError(f"unexpected thirteenth initializer: {first[12]}")
    if first[13][1] != [("local_time_offset",0,11)]:
        raise ValueError(f"unexpected fourteenth initializer: {first[13]}")


def describe(data):
    counts, exported, names, nrelocs, first = data
    print(f"Native image inventory: {counts[25]} IET_MAIN, {exported} export records, "
          f"{nrelocs} symbol references across {names} distinct names", flush=True)
    for i, (entry, refs) in enumerate(first):
        print(f"  {i+1:2d} {entry:#08x}: " + ", ".join(f"{n}+{off}" for n,off,_ in refs), flush=True)

def bootstrap(binary, root, env):
    p = subprocess.run([binary, "-db"], cwd=root, env=env, stdin=subprocess.DEVNULL,
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180)
    log = p.stdout.decode(errors="replace")
    if p.returncode or not re.search(r"^Errs:0\b", log, re.M):
        raise ValueError("native cross-compilation failed:\n"+log[-2500:])
    return log

def run(binary, jdks, managed, air, heap_source, capture_only):
    binary = binary.resolve(strict=True)
    env = {k:v for k,v in os.environ.items() if not k.startswith("AIWN_")}
    env.update(SDL_VIDEODRIVER="dummy", SDL_AUDIODRIVER="dummy", AIWN_BLOCK_BACKEND="1",
               AIWN_BLOCK_STRICT="1", AIWN_CIR_LEGACY_OPT="0", AIWN_CIR_TYPED_LOCALS="1",
               AIWN_CIR_VALUE_ARGS="1")
    with tempfile.TemporaryDirectory(prefix="hcrt-jvm-probe-") as tmp:
        root = Path(tmp)
        shutil.copytree(ROOT/"Src", root/"Src")  # -db writes STAGE1.HC
        for name in ("Doc", "God"):
            (root/name).symlink_to(ROOT/name)
        bootstrap(binary, root, env)
        initial = inventory(root/"HCRT2.BIN")
        validate(initial)
        describe(initial)
        out = root/"classes"
        out.mkdir()
        n_extra = 3 if heap_source or capture_only else int(managed)
        entries = initial[-1][:len(PREFIX) + n_extra]
        (out/"request.txt").write_text("".join(f"{entry:x}\n" for entry,_ in entries))
        env["AIWN_HCRT_JVM_PROBE_DIR"] = str(out)
        log = bootstrap(binary, root, env)
        check = inventory(root/"HCRT2.BIN")
        validate(check)
        if entries != check[-1][:len(entries)]:
            raise ValueError("startup records changed between capture and baseline")
        expected = [f"{entry:x} {name} {off}" for (entry, _), (name, off) in zip(entries, PREFIX)]
        args = [row.replace(" ", ":") for row in expected]
        args = ["HcrtInit"+row for row in args]
        if n_extra >= 1:
            entry, _ = entries[len(PREFIX)]
            expected.append(f"{entry:x} SetGs 0 cpu_structs 0")
            args.append(f"HcrtInit{entry:x}")
        if n_extra == 3:
            alloc_entry, _ = entries[-2]
            time_entry, _ = entries[-1]
            expected.extend((f"{alloc_entry:x} aiwnios_boot_task 0 __CAlloc 0",
                             f"{time_entry:x} local_time_offset 0"))
            args.extend((f"HcrtInit{alloc_entry:x}", f"HcrtInit{time_entry:x}"))
        got = re.findall(r"^hcrt-jvm: emitted ([^\r\n]+)$", log, re.M)
        if sorted(got) != sorted(expected) or "duplicate or unwritable" in log:
            raise ValueError(f"missing, ambiguous or different capture; "
                             f"build with -DAIWN_JVM_HCRT_PROBE=ON; got {got!r}")
        if capture_only:
            print("Captured AIR bytecode for all 14 records. No JVM execution requested.")
            return
        if not jdks:
            javac = shutil.which("javac")
            if not javac: raise ValueError("javac missing from PATH")
            jdks = [Path(javac).resolve().parents[1]]
        for jdk in jdks:
            javac, java = jdk/"bin/javac", jdk/"bin/java"
            sources = [air/"runtime/java/air/runtime/NativeMemory.java",
                       Path(__file__).parent/"HcrtStartupPrefix.java"]
            main = "HcrtStartupPrefix"
            if n_extra >= 1:
                sources += [air/"runtime/java/air/runtime/TaskContext.java",
                            air/"runtime/java22/air/runtime/NativeCalls.java",
                            Path(__file__).parent/"HcrtManagedStartup.java"]
                main = "HcrtManagedStartup"
            if heap_source:
                main = "HcrtHeapStartup"
                sources += [heap_source, Path(__file__).parent/"HcrtHeapStartup.java"]
            subprocess.run([javac, "-d", out, *sources], check=True, timeout=45)
            # Do not enable native access or load any native Aiwnios library.
            subprocess.run([java,"-Xverify:all","-cp",out,main,*args], check=True, timeout=45)
        if heap_source:
            print("Stopped before record 15 (first mon_start_days1 element); no native fallback.")
        elif managed:
            print("Stopped before record 13: aiwnios_boot_task=__CAlloc(sizeof CTask); no native fallback.")
        else:
            print("Stopped before record 12: SetGs(&cpu_structs[0]); no native fallback.")

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    g=parser.add_mutually_exclusive_group(required=True)
    g.add_argument("--inventory", type=Path, help="read the native patch table only")
    g.add_argument("--run", type=Path, help="native Aiwnios binary built with AIWN_JVM_HCRT_PROBE=ON")
    parser.add_argument("--jdk", action="append", type=Path, help="JDK home (repeatable)")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--managed", action="store_true", help="also run real SetGs (JDK 22+)")
    heap_default = ROOT/"runtime/jvm/aiwnios/runtime/DataHeap.java"
    mode.add_argument("--heap", action="store_const", const=heap_default, dest="heap_source",
                      help="run SetGs, __CAlloc and local_time_offset using the in-tree heap (JDK 22+)")
    mode.add_argument("--heap-source", type=Path, help="run --heap using the specified DataHeap.java")
    mode.add_argument("--capture-heap", action="store_true", help="compile records 1 through 14 without launching Java")
    parser.add_argument("--air-runtime", type=Path, default=ROOT/"vendor/air",
                        help="AIR source tree providing the Java runtime")
    args=parser.parse_args()
    try:
        if args.inventory:
            data=inventory(args.inventory)
            describe(data)
        else:
            heap_source = args.heap_source.resolve(strict=True) if args.heap_source else None
            run(args.run,args.jdk,args.managed,args.air_runtime.resolve(strict=True),
                heap_source,args.capture_heap)
    except (OSError,ValueError,struct.error,subprocess.SubprocessError) as e:
        raise SystemExit(str(e))
