# Tinkwanios compiler compatibility

The HolyC files here are unchanged from [Tinkwanios 5.25.2](https://github.com/tinkeros/Tinkwanios/tree/bbdf1b8c97066ffe209e8e0a47f75a27dbf5f9a1)
by The Tinkerer. See [LICENSE](LICENSE). No upstream checkout or network
access is needed to run them.

```sh
bazel test //tests:tinkwanios_tests
bazel test --config=cranelift //tests:tinkwanios_tests
./scripts/test-wasm.sh tinkwanios
./scripts/test-jvm.sh tinkwanios
```

[The native harness](../../../scripts/test-native.sh) runs the same cases
with either Bazel or CMake. A HolyC error can leave the shell exit code
at zero, so the [runner](../run-tinkwanios.sh) checks a completion marker
and the result of each program.

| Original path | Required outcome |
| --- | --- |
| `Demo/Bitfield.HC` | All 65 checks pass, including packed layout, truncation, adjacent fields and single evaluation of a write target. |
| `Demo/FirstSize.HC` | Sizes of 48 and 40 bytes, one copied and zeroed student, and three correctly copied array entries. |
| `Demo/Tests/CompilerFix.HC` | Clearing the low bit of −200 with `&=~1` leaves it unchanged. |
| `Demo/Compiler/RmParTest.HC` | `RmParens.HC` transforms `RmParTestCases.HC` into the exact 2,255 bytes of `RmParExpected.HC` on a temporary drive. |

Aiwnios also checks pointer depth, explicit overrides and side effects
in [FirstSizeEdge.HC](../FirstSizeEdge.HC), and signed fields, full-width
values and comma-separated declarations in [BitfieldEdges.HC](../BitfieldEdges.HC).
These two regression tests are local, not upstream files.

### Backend coverage

The Wasm harness mounts the original `Bitfield.HC` and `FirstSize.HC`
in one guest. It requires all 65 bitfield checks plus the copied and
zeroed records before the guest can write its pass marker.

The JVM harness [loads](../TinkPrompt.HC) the original `FirstSize.HC`,
`Bitfield.HC` and `CompilerFix.HC` in the headless prompt. It checks the
record output, all 65 bitfield assertions and the compiler result, then
reads the packed fields again in a fresh compiler context. A separate
[alias check](../FrameAlias.HC) rejects an escaping local pointer but
accepts one used in the same frame.

On the JVM, `ClassRep` completes without printing
the member rows in the headless prompt, and `RmParTest.HC` needs the
unlinked `VirtFilesDel` path in `FileWrite`. Native CI checks the member
rows and the edited file. The JVM prompt spells the internal signed
word type `I64`; the native `FirstSizeEdge.HC` probe expects `I64i`.

### Language scope

A default of `firstsize` uses the size of the first argument's base
type, even if a later parameter has another default. An explicit
argument overrides the default. Packed integer members support reads
and plain assignment through `.` and `->`. Use member assignments, not
aggregate initialization. Taking a field's address, compound updates
and locked accesses are unsupported.

### Desktop suite

`Misc/OSTestSuite.HC` is the interactive driver for the full Tinkwanios
desktop. It requires its own asset tree (including `Adam/Opt/Utils` and
the TinkerOS graphics demos), posts input, and writes the guest registry
and files. The file here is for reference. CI runs the compiler cases
above, not the interactive demo tour.
