# Experimental LLVM IR to AIR bridge

`llvm2air.py` accepts LLVM IR, emits x86-64 SysV functions via AIR, and uses
LLVM's native tooling only to lay out global data. This is separate from the
HolyC build. Unsupported operations and ABIs fail rather than falling back.
The pinned stock TinyCC revision `79ba990875c3c316f8cd06672896063e38f40887`
builds on x86-64 Linux, without any native compiler fallback for its functions.
The link includes a separate host-compiled floating-point shim, libc and CRT.

Use Python with `requirements.txt`, matching LLVM tools (`llvm-extract`,
`llc`, and `clang-23`), and the `airc` built from `vendor/air`.

```sh
cmake -S vendor/air -B /tmp/aiwn-air
cmake --build /tmp/aiwn-air
cd tools/llvm-to-air
AIRC=/tmp/aiwn-air/airc python3 -m unittest -v test_llvm_switch test_llvm_switch_fuzz test_llvm_lowering
python3 float_tests/air_smoke.py /tmp/aiwn-air/airc
```

See [float_tests](float_tests/README.md) for runtime shim flags and coverage.

## Whole TinyCC

Point `TINYCC_SOURCE` to an unmodified TinyCC Git checkout at the pinned revision.
The driver exports its committed source to a fresh directory, captures LLVM IR
for every stock TinyCC object, and checks symbols and archive bytes before linking.

```sh
export AIRC=/tmp/aiwn-air/airc
python3 whole_gate.py --source "$TINYCC_SOURCE" --out /tmp/tinycc-air \
  --converter "python3 $PWD/llvm2air.py" -j 4
python3 -m unittest -v test_whole_gate
```

In the reported `tinycc-*` directory, `summary.json` records object provenance:

```sh
cd /tmp/tinycc-air/tinycc-EXAMPLE/src
make -j4 libtcc1.a
make -j4 test LDFLAGS="$PWD/../air-float-runtime.o"
```

The test flag supplies the same separate shim to native programs that link
`libtcc.a`. It does not replace compiler functions in the archive.
