CHashDefineStr *DefEntry(U8 *key) {
  CHashTable *t=Fs->hash_table;
  CHashDefineStr *d=t->body[HashIdx(key,t->mask)];
  I64 i;
  for (;d;d=d->next) {
    if (d->type&HTT_DEFINE_STR) {
      for(i=0;key[i] && key[i]==d->str[i];i++);
      if (key[i]==d->str[i]) return d;
    }
  }
  return NULL;
}
U8 *DefLink(U8 *key) { CHashDefineStr *d=DefEntry(key); if(d) return d->src_link; return NULL; }
U64 DefDigest(U8 *key) {
  CHashDefineStr *d=DefEntry(key);
  I64 i,j;
  U8 *item,*copy;
  U64 h=14695981039346656037;
  if (!d || d->cnt<1 || d->cnt>128) return 0;
  copy=d->data;
  for(i=0;i<d->cnt;i++) {
    item=d->sub_idx[i];
    for(j=0;j<128;j++) {
      if (*item!=*copy) return 0;
      h=(h^*item)*1099511628211;
      copy++;
      if (!*item++) break;
    }
  }
  if (*copy) return 0; return h;
}
I64 CmpBytes() { return sizeof(CCmpGlbls); }
U64 CmpDigest() {
  U64 h=14695981039346656037;
  I64 i;
  for(i=0;i<TK_TKS_NUM;i++) {
    h=(h^cmp.dual_U16_tokens1[i])*1099511628211;
    h=(h^cmp.dual_U16_tokens2[i])*1099511628211;
    h=(h^cmp.dual_U16_tokens3[i])*1099511628211;
    h=(h^cmp.binary_ops[i])*1099511628211;
  }
  return h;
}
