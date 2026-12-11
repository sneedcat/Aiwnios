U0 ManagedScalarDims(CCmpCtrl *cc,I64 mode,CArrayDim *dim) {
  // For non-array declarators this is exactly PrsArrayDims's initialization.
  if(cc->token=='[') LexExcept(cc,"Array declarators not bound in the scalar JVM profile");
  dim->next=NULL;
  dim->cnt=0;
  dim->total_cnt=1;
}

U0 LoopBind(CCmpCtrl *cc) {
  CHashTable *h=HashTableNew(64);
  CHashClass *i=cmp.internal_types[RT_I64-RT_I0];
  cc->htc.hash_table_lst=cc->htc.glbl_hash_table=cc->htc.local_hash_table=cc->htc.define_hash_table=h;
  cc->htc.hash_mask=HTG_TYPE_MASK-HTT_IMPORT_SYS_SYM;
  i->str=StrNew("I64");
  HashAdd(i,h);
  CmpAddKw(h,"while",KW_WHILE);
  CmpAddKw(h,"for",KW_FOR);
  CmpAddKw(h,"if",KW_IF);
  CmpAddKw(h,"else",KW_ELSE);
  CmpAddKw(h,"break",KW_BREAK);
  CmpAddKw(h,"return",KW_RETURN);
  Lex(cc);
}
U8 *LoopFunction(CCmpCtrl *cc,I64 function_index) {
  ManagedDeclScratch *decl;
  CHashClass *type;
  CHashFun *f;
  CMemberLst *m;
  if(cc->token==TK_EOF) return NULL;
  cc->htc.local_var_lst=cc->htc.fun=NULL;
  cc->fun_lex_file=cc->lex_include_stk;
  decl=CAlloc(sizeof(ManagedDeclScratch));
  if(cc->token!=TK_IDENT || !(decl->klass=cc->hash_entry))
    LexExcept(cc,"Expected a function result type");
  Lex(cc);
  type=PrsType(cc,&decl->klass,&decl->mode,NULL,&decl->name,
       &decl->fun_ptr,&decl->symbol,&decl->dim,0);
  if(type!=cmp.internal_types[RT_I64-RT_I0] || !decl->name || decl->fun_ptr ||
     decl->symbol || cc->token!='(')
    LexExcept(cc,"Expected a new signed word function");
  f=PrsFunJoin(cc,type,decl->name,0);
  Free(decl);
  if(f->arg_cnt>16 || cc->token!='{')
    LexExcept(cc,"Expected a function body with at most sixteen word parameters");
  for(m=f->member_lst_and_root;m;m=m->next)
    if(m->member_class!=type || m->fun_ptr || !m->cir_local_id ||
       m->flags&(MLF_DFT_AVAILABLE|MLF_DOT_DOT_DOT|MLF_LASTCLASS))
      LexExcept(cc,"Only plain word parameters in the JVM profile");

  // A managed function's address in this parser is a module symbol slot,
  // never a machine address. The ordinary HolyC KCAL marker preserves the
  // distinction from an integer literal through CIR lowering.
  f->exe_addr=function_index+1;
  LBtr(&f->flags,Cf_EXTERN);
  if(cc->ir) CirFreeAll(cc);
  COCInit(cc);
  cc->flags&=~CCF_HAS_RETURN;
  cc->stmt_lvl=0;
  cc->fun_last_exp=0;
  cc->htc.local_var_lst=cc->htc.fun=f;
  PrsStmt(cc);
  if(!(cc->flags&CCF_HAS_RETURN))
    LexExcept(cc,"Expected explicit return");
  for(m=f->member_lst_and_root;m;m=m->next)
    if(m->member_class!=type || !m->cir_local_id)
      LexExcept(cc,"Only typed plain word locals in the JVM profile");
  return f->str;
}
I64 LoopSignature(CCmpCtrl *cc,I64 field) {
  if(!field) return cc->htc.fun->arg_cnt;
  return cc->htc.fun->member_cnt;
}
I64 LoopVariable(CCmpCtrl *cc,I64 i) {
  CMemberLst *m=cc->htc.fun->member_lst_and_root;
  while(i-- && m) m=m->next;
  if(!m || !m->cir_local_id) return 0;
  return -((m->cir_local_id<<4)|RT_I64);
}
I64 LoopOpcode(I64 n) {
  switch(n) {
  case 0: return IC_LABEL;
  case 1: return IC_JMP;
  case 2: return HC_C_GOTO_IF;
  case 3: return IC_RET;
  case 4: return HC_C_BASE_PTR;
  case 5: return IC_ASSIGN;
  case 6: return IC_DEREF;
  case 7: return IC_CALL_INDIRECT;
  case 8: return IC_ADD_EQU;
  case 9: return IC_SUB_EQU;
  case 10: return IC_MUL_EQU;
  case 11: return HC_C_PRE_INC;
  case 12: return HC_C_POST_INC;
  case 13: return HC_C_PRE_DEC;
  case 14: return HC_C_POST_DEC;
  }
  return -1;
}
I64 LoopData(CCmpCtrl *cc,I64 i,I64 key) {
  CIRNode *node=cc->ir->node[cc->ir->order[i]];
  switch(key) {
  case 0: return node->idx;
  case 1: return node->arg1;
  case 2: return node->arg2;
  case 3: return node->local_id;
  case 4: return node->raw==RT_I64;
  case 5: return node->ic_class;
  case 6: return node->length;
  }
  return 0;
}
