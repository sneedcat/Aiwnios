# Experimental LLVM IR to AIR bridge

`llvm2air.py` accepts LLVM IR, emits x86-64 SysV functions via AIR, and uses
LLVM's native tooling only to lay out global data. This is separate from the
HolyC build. Unsupported operations and ABIs fail rather than falling back.
The stock TinyCC whole build has not passed.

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
