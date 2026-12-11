U0 JVMTypeOracle(U8 *name)
{
  CHashClass *klass=HashFind(name,Fs->hash_table,HTT_CLASS),*field;
  CMemberLst *m;
  CArrayDim *dim;
  U8 *base="-";
  if (!klass) {
    "missing-type %s\n",name;
    return;
  }
  if (klass->base_class) base=klass->base_class->str;
  "record %s %d %d %d %s\n",name,klass->size,klass->raw_type,klass->member_cnt,base;
  for (m=klass->member_lst_and_root;m;m=m->next) {
    field=OptClassFwd(m->member_class);
    field-=field->ptr_stars_cnt;
    "member %s %s %s %d %d %d %d %d %d %d\n",name,m->str,field->str,m->member_class->ptr_stars_cnt,
      m->offset,m->size,field->raw_type,m->dim.total_cnt,m->flags,m->dim.cnt;
    for (dim=m->dim.next;dim;dim=dim->next)
      "dim %s %s %d %d\n",name,m->str,dim->cnt,dim->total_cnt;
  }
}
U0 JVMAllTypes()
{
  CHashTable *h=Fs->hash_table;
  CHash *entry;
  I64 slot;
  while (h) {
    for (slot=0;slot<=h->mask;slot++)
      for (entry=h->body[slot];entry;entry=entry->next)
        if ((entry->type&HTT_CLASS) && entry->str &&
             HashFind(entry->str,Fs->hash_table,HTT_CLASS)==entry)
          JVMTypeOracle(entry->str);
    h=h->next;
  }
}
JVMAllTypes;
ExitAiwnios(0);
