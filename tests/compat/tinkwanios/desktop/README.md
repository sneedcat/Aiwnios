# Tinkwanios desktop compatibility

This opt-in layer keeps Tinkwanios-specific HolyC out of the Aiwnios boot
and compiler. [INVENTORY.md](INVENTORY.md) records the symbol lookups and
literal file references for the exact upstream `Misc/OSTestSuite.HC` at
`bbdf1b8c97066ffe209e8e0a47f75a27dbf5f9a1`. Upstream-derived code
identifies its source and uses the [upstream license](../LICENSE).

## What works

`Load.HC` loads the helpers in Adam so child tasks inherit them. It
provides task lookup, plain/compressed file lookup, bounded random
integers, CPU reporting, document comment/uncomment, 16/24/32-bit waveform
generation, and array allocation/resize helpers. Array resizing preserves
the old allocation on a failed resize and copies only the old readable
extent on a grow. A zero-element array resize is rejected without
changing the caller's pointer.

`Smoke.HC` exercises real task discovery and retirement, the self-filter,
both directions of the `.Z` fallback, random bounds, DolDoc round-trip,
non-silent 440 Hz PCM, and array growth, shrink and overflow. Run it
against an existing native build:

```sh
python3 tests/compat/tinkwanios/desktop/run.py \
  --binary /path/to/aiwnios --boot /path/to/native-build
```

For the exact desktop driver, pass an existing clean checkout of the
pinned Tinkwanios revision with `--upstream /path/to/Tinkwanios`. The
runner copies assets and boot files onto a fresh test drive, loads the
compatibility layer, then includes the **unmodified** upstream suite.
It requires a completion marker and also treats HolyC compiler errors
as failures even if the native shell exits zero. It does not record a
full desktop pass today.

```sh
python3 tests/compat/tinkwanios/desktop/catalog.py \
  --binary /path/to/aiwnios --boot /path/to/native-build \
  --upstream /path/to/Tinkwanios
```

## Ordered blockers and next steps

The exact native suite originally entered a missing MakeUtils fallback
(line 3), then stopped at `IsFileZorNotZ` (line 167). Loading the task
and disk helpers removed both; loading `RandRange` removed the next
failure at line 246. With the full overlay the first compiler error is
still **`SetScreenSaverTimeout` at line 391**.

1. **Screensaver and palette:** implement real screensaver activation,
   cancellation on input, frame routing and palette restoration. The
   original driver also directly reads `gr.scrn_saver_timeout` at line
   2803; upstream `Kernel/KernelA.HH` adds screensaver storage and a draw
   callback to `CGrGlbls`, and `Adam/Gr/GrScrn.HC` uses that state in
   `GrScreenSaverUpdate` during rendering. Adding a setter alone cannot
   work. Paint and the optional palette demos also need the real extended
   palette and paint resources; see `Adam/Gr/GrPaint.HC` and
   `Adam/Gr/PalGen.HC`.
2. **Boot assets and modules:** keep Tinkwanios's apps, audio and game data
   on the staged guest drive. `CubeGame` and `JukeBox` are loaded in their
   own child tasks by the suite, not missing built-ins. `MakeHome.HC`
   generates the personal menu required by the first interactive test.
   MD5 and PNG use the upstream Adam modules on demand. WAV, MP3 and TTS
   probe optional loaded modules; skipping those is not a successful
   audio result.
3. **Reports and host capability:** `HeapLog` and `HeapLogSizeRep` need an
   allocator snapshot that matches the actual allocator's metadata. Do
   not use the upstream caller fields on a layout that lacks them.
   `MemRep` can report task heap accounting with the matching ABI.
   Firmware, physical memory maps and ATA/PCI reports are genuinely
   unsupported in the hosted desktop; upstream's hosted implementation
   also reports that limitation. Raw disk checks require a guest block
   device, not the host-directory test drive.
4. **Backends and timing:** rerun the unchanged suite on a graphical
   native target once it compiles and can drive the first task. Check
   saved results instead of interpreting successful task creation as
   success. The prior JVM headless run fails before the tour at the
   `adam_task->hash_table` lookup, a separate desktop bootstrap issue.
   The compiler/VFS fixture tests in the parent directory are independent.

The static inventory deliberately includes conditional dependencies
and references in executable strings. Computed names and compressed
source need runtime tracing. Neither those untested paths nor names
visible in the native hash are claimed as working.
