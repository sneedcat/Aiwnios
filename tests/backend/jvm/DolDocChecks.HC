I64 JvmDocLayout(I64 field) {
  switch(field) {
  case 0: return sizeof(CDolDocGlbls);

  }
  return 0;
}

U0 JvmDocDefaults() {
  // Native DocInit sets text to TX+T, and this bitmap is independent of parsing.
  doldoc.dft_de_flags[DOCT_TEXT]=DOCEF_TAG;
  doldoc.type_flags_data[0]=1<<DOCT_DATA|1<<DOCT_HEX_ED|1<<DOCT_CHECK_BOX;
}

I64 JvmDocExercise(U8 *name,U8 *a,U8 *b) {
  CDoc *doc=DocNew(name);
  Bool ok;
  doc->flags|=DOCF_PLAIN_TEXT|DOCF_NO_CURSOR;
  DocPutS(doc,a);
  doc->cur_entry=doc->head.next;
  doc->cur_col=2;
  DocPutS(doc,b);
  ok=DocWrite(doc);
  DocDel(doc);
  return ok;
}
