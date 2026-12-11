// Separate functions own independent static storage, including when the
// loaded HCRT and the JIT compiler reuse their internal statics symbol names.
I64 StaticSlotA(I64 step) {
  static I64 s;
  s += step;
  return s;
}

I64 StaticSlotB(I64 step) {
  static I64 s;
  s += step;
  return s;
}

I64 a1=StaticSlotA(3), b1=StaticSlotB(2);
I64 a2=StaticSlotA(3), b2=StaticSlotB(2);
if (a1!=3 || a2!=6 || b1!=2 || b2!=4) {
  "FAIL static slots: A %d %d, B %d %d\n",a1,a2,b1,b2;
  ExitAiwnios(1);
}
"PASS: independent JIT static slots\n";
ExitAiwnios(0);
