# Probe real HCRT startup statements on the JVM

This developer test runs the first **11 ordered IET_MAIN records** from the x64
HCRT. It is not a JVM boot of Aiwnios. Native Aiwnios performs the two
self-hosted HolyC compilations; a separate JVM runs the resulting startup
bytecode without a native Aiwnios library, embedded code pointers, or fallback.

Configure a native Clang Aiwnios build as usual with
`-DAIWN_BACKEND=MIR -DAIWN_SKIP_BOOTSTRAP=ON -DAIWN_JVM_HCRT_PROBE=ON`.
Only the optional probe build contains the capture hook. Run it from this
source tree with JDK 21 or later:

```sh
python3 tests/backend/jvm/probe.py --run /path/to/aiwnios
# Optional: run the very same emitted classes through two JDKs
python3 tests/backend/jvm/probe.py --run /path/to/aiwnios \
    --jdk /usr/lib/jvm/java-21-openjdk --jdk /usr/lib/jvm/java-27-openjdk
# Inspect a native x64 layout without rebuilding or invoking Java
python3 tests/backend/jvm/probe.py --inventory /path/to/HCRT2.BIN
```

The driver copies the unmodified HolyC sources into a temporary boot root.
Native `-db` compiles `FULL_PACKAGE.HC`, which calls self-hosted `Cmp` on
`STAGE1.HC` and writes `HCRT2.BIN`. The loader normally resolves symbols in
`LoadPass1` and executes IET_MAIN in patch-table order in `LoadPass2`. These
thunks are anonymous, separate from exported HolyC methods. The first build
identifies the real IET_MAIN offsets and symbol relocation records; the second
captures the corresponding borrowed AIR before native instruction selection.
A run refuses to execute the probe if locations, symbol names or addends do not
match. There is no assumption that total native code bytes are deterministic.

For this scalar-store subset, the resolver supplies the address of a
Java-owned relocation cell as one `long` argument instead of a native
`AIR_DATA_ADDR`. AIR emits the rest of each original function, including
the pointer load, literal, float bit conversion if present, and store.
Java binds each cell to its symbol base plus the original addend. It poisons
the memory first, executes the classfiles under `-Xverify:all`, and checks
every word and both adjacent canaries after **each** initializer.

The first writes initialize `sys_os_version=5.030`, `target_fps=30.0`, and the
nine `cnts` fields from `Src/KGlbls.HC`. Record 12 is an import call:
`SetGs(&cpu_structs[0])` needs addressable CPU storage and per-thread GS.
Record 13, `aiwnios_boot_task=__CAlloc(sizeof CTask)`, needs the bootstrap
task/heap and a genuine zeroing allocator: in this snapshot the arguments
are 3126 and zero (default heap). Simply returning an arbitrary pointer
or skipping the calls would not implement either statement.

On local x64 `02426f7` with typed locals/value arguments and the default
inliner off, the patch table contained 21,769 initializer records, 1,812
named export records (not all functions) and 26,328 relocation sites across
271 distinct symbol names. The Java test checks an ordered functional
prefix, not a percent-complete estimate. It does not initialize FS/GS, run
the scheduler, execute KMain, or enter the HolyC prompt.

## Optional: the first real host import (JDK 22+)

With a runtime providing AIR's managed-call registry and mutable
`TaskContext`, test **12** ordered startup records instead:

```sh
python3 tests/backend/jvm/probe.py --run /path/to/aiwnios --managed \
    --jdk /path/to/jdk-27 --air-runtime /path/to/air
```

This emits record 12's actual AIR call and pointer arithmetic into a class.
The two inputs are Java-owned relocation cells for the allowlisted SetGs
callback and the zeroed 64-element CPU array. For this x64 HCRT, CCPU has
a 272-byte stride. The harness asserts that scoped GS changes to CCPU[0]
exactly once, with FS unchanged; it does not touch native hardware TLS or
call a native Aiwnios function. The original HolyC declaration is U0;
this older scalar AIR represents the indirect call as J:J, so the explicitly
registered Java adapter returns zero. The top-level IET_MAIN return is ignored.

The verified extended run stops **before** statement 13. A real allocator must
return a zeroed 3,126-byte task payload with the expected CMemUnused metadata
and its default-heap ownership. Native MAlloc uses the current Fs heap when
the heap argument is null; later MSize/Free and HolyC record access use
metadata adjacent to the payload. Unsafe.allocateMemory alone does not meet
this contract. The initial host task/heap established in C Boot is distinct
from the HolyC task being allocated here.
