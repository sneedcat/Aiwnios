#include "TaskSecond.HC"
I64 *out=CAlloc(9*sizeof(I64));
CTask *saved=Fs,*child=Spawn(&SecondTask,out,"JVM scheduler oracle",-1,Fs);
if (!child || child==saved) ExitAiwnios(81);
I64 attempts=0;
while (!out[0] && attempts++<32) Yield;
if (!out[0]) ExitAiwnios(82);
// The native task may have run its exit path already: don't dereference
// child at this point. Its captured links and payload are still observable.
"task-second %d %d %d %d %d %d %d %d %d\n",out[0],out[1]==child,
  out[2]==Gs,out[3]==saved,out[4]==saved->hash_table,out[5]!=saved->data_heap,
  out[7]!=0,out[8],out[6];
Free(out);
ExitAiwnios(0);
