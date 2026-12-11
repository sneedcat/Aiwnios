I64 JvmDocLiteral(CCmpCtrl *cc)
{
  I64 negate=0,value;
  if (cc->token=='-'||cc->token=='+') {
    negate=cc->token=='-';
    Lex(cc);
  }
  if (cc->token!=TK_I64 && cc->token!=TK_CHAR_CONST)
    JvmUnsupportedDocLayout;
  value=cc->cur_i64;
  Lex(cc);
  if (negate) value=-value;
  return value;
}

U0 JvmDocReleaseLex(CCmpCtrl *cc)
{
  if (cc->cur_str) Free(cc->cur_str);
  cc->cur_str=NULL;
}

CDoc *JvmDocReadWelcome(U8 *name)
{
  CDoc *doc;
  if (Fs->display_doc || Fs->put_doc || Fs->border_doc) return NULL;
  doc=DocRead(name,DOCF_NO_CURSOR|DOCF_DONT_SWAP_OUT);
  Fs->put_doc=Fs->display_doc=doc;
  doc->user_data=Bt(&Fs->display_flags,DISPLAYf_SHOW) |
      2*Bt(&Fs->win_inhibit,WIf_SELF_DOC);
  LBts(&Fs->display_flags,DISPLAYf_SHOW);
  Fs->win_inhibit&=~WIF_SELF_DOC;
  WinToTop(Fs);
  return doc;
}

U0 JvmDocAssertNoBins(CDoc *doc) {
  if (doc->bin_head.next!=&doc->bin_head) JvmUnsupportedDocLayout;
}

I64 JvmDocVerifyRead(CDoc *doc) {
  CDocEntry *e;
  I64 n=0,links=0;
  if (!doc || !DocRecalc(doc)) return 0;
  for(e=doc->head.next;e!=doc;e=e->next) {
    if (e->type_u8==DOCT_ERROR) return 0;
    if (e->type_u8==DOCT_LINK) links++;
    n++;
  }
  return (links<<32)|n;
}

U0 JvmDocFreeMarkupTables() {
  CHash *e,*next;
  I64 i;
  if (!doldoc.hash) return;
  for (i=0;i<=doldoc.hash->mask;i++)
    for (e=doldoc.hash->body[i];e;e=next) {
      next=e->next;
      Free(e->str);
      Free(e);
    }
  Free(doldoc.hash->body);
  Free(doldoc.hash);
  doldoc.hash=NULL;
}
