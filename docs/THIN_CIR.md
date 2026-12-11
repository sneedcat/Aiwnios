# CIR as the HolyC frontend handoff

The C bootstrap parser and the self-hosted HolyC parser still emit CIR. CIR keeps
source order and records typed operands, lvalues, calls, labels, source locations
and symbols. The parser does not choose physical registers, combine runtime
expressions, or generate machine code.

For AIR and Cranelift, CIR preparation only resolves semantic details that the
lowering contract requires:

- Determine operand types and widths and preserve HolyC conversions.
- Populate default/variadic call operands and resolve symbol relocation kinds.
- Legalize indexing and member addresses, assign simple frame homes, and
  preserve explicit register bindings and debugger metadata.
- Evaluate values required at compile time, such as dimensions and defaults.
  This is language semantics, separate from optimization of runtime CIR.

The AIR and Cranelift paths do not run CIR runtime constant folding,
commutative-expression rewrites, redundant arithmetic/cast deletion, combined
address rewrites, or heuristic register selection. Their optimizers see the
lowered program. The self-hosted compiler also leaves the ordinary signed
integer-to-float literal conversion to backend lowering when it owns
optimization. Explicit relocations and layout are still recorded before the
handoff.

MIR's older compatibility passes are unchanged. To compare the old CIR pass
order under the same AIR or Cranelift binary, set `AIWN_CIR_LEGACY_OPT=1` for both
bootstrap and subsequent invocations. Do not share generated HCRT images across
benchmark arms.

For a native stage-0 check of CIR shape and language semantics:

```sh
python3 tests/backend/check_thin_cir.py /path/to/aiwnios --backend air
python3 tests/backend/check_thin_cir.py /path/to/cranelift-aiwnios --backend cranelift
```

This is still one typed CIR representation for the production parser. It is
not an alternate grammar, a direct-to-AIR scanner, or AIR-to-MIR conversion.
