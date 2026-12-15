class CompatBits { U8 lo:4; U8 hi:4; };
I64 CompatSize(U8 *p,I64 size=firstsize) { return size; }
I64 CompatCheck()
{
  CompatBits a;
  I64 n=0;
  a.lo=3;
  a.hi=10;
  BitFieldSet(&n,2,3,7);
  return CompatSize(&n)==8 && CompatSize(&a)==1 && BitFieldGet(&n,2,3)==7 && n==28 && a.lo==3 && a.hi==10;
}
if (CompatCheck()) "TINKWANIOS_PROMPT_PASS\n";
