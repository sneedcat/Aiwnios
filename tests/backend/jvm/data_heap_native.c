#include "aiwn_mem.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
_Thread_local CTask *Fs;
char *WhichFun(char *p) {
  (void)p;
  return NULL;
}
void AIWNIOS_throw(uint64_t code) {
  fprintf(stderr, "unexpected heap exception: %llx\n",
          (unsigned long long)code);
  abort();
}
int main(void) {
  printf("layout %zu %zu %zu %zu %zu %zu %zu %zu %zu\n", sizeof(CMemUnused),
         offsetof(CMemUnused, hc), offsetof(CMemUnused, caller1),
         offsetof(CMemUnused, caller2), offsetof(CMemUnused, which_bucket),
         offsetof(CMemUnused, sz), sizeof(CHeapCtrl),
         offsetof(CHeapCtrl, hc_signature), offsetof(CHeapCtrl, used_u8s));
  CTask task = {0}, alt = {0};
  Fs = &task;
  task.heap = HeapCtrlInit(NULL, &task, 0);
  alt.heap = HeapCtrlInit(NULL, &alt, 0);
  printf("null %d %d %lld\n", A_CALLOC(0, NULL) == NULL,
         A_MALLOC(0, NULL) == NULL, (long long)MSize(NULL));
  A_FREE(NULL);
  for (int n = 1; n <= 1100; n++) {
    void *p = A_MALLOC(n, &alt);
    if (!p)
      return 2;
    memset(p, 0xbd, n);
    A_FREE(p);
    for (int mode = 0; mode < 3; mode++) {
      CHeapCtrl *hp = mode ? alt.heap : task.heap;
      void *route = mode == 0   ? NULL
                    : mode == 1 ? (void *)alt.heap
                                : (void *)&alt;
      unsigned char *p = A_CALLOC(n, route);
      if (!p)
        return 2;
      CMemUnused *h = ((CMemUnused *)p) - 1;
      int ok = 1;
      for (int i = 0; i < n; i++)
        if (p[i])
          ok = 0;
      if (!ok || h->hc != hp || h->which_bucket != 0 || hp->used_u8s != h->sz)
        return 3;
      printf("%d %d %lld\n", n, mode, (long long)MSize(p));
      A_FREE(p);
      if (hp->used_u8s)
        return 4;
    }
  }
  unsigned char *p = A_CALLOC(3126, NULL);
  if (!p || MSize(p) != 3126 || ((CMemUnused *)p)[-1].hc != task.heap)
    return 5;
  for (int i = 0; i < 3126; i++)
    if (p[i])
      return 6;
  printf("boot %lld\n", (long long)MSize(p));
  A_FREE(p);
  HeapCtrlDel(alt.heap);
  HeapCtrlDel(task.heap);
}
