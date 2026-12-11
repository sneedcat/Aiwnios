I64 ExpressionSize(I64 n) {
  switch(n) {
  case 0: return sizeof(CHashClass);
  case 1: return sizeof(CPrsStk);
  case 2: return sizeof(CIntermediateStruct);
  case 3: return IC_ICS_NUM;
  case 4: return offset(CIntermediateStruct.arg_cnt);
  }
  return 0;
}
U0 ExpressionTypes(CHashClass *i,CHashClass *f,CHashClass *u0) {
  i->size=8; i->raw_type=RT_I64; i->type=HTT_INTERNAL_TYPE;
  f->size=8; f->raw_type=RT_F64; f->type=HTT_INTERNAL_TYPE;
  u0->size=0; u0->raw_type=RT_U0; u0->type=HTT_INTERNAL_TYPE;
  cmp.internal_types[RT_I64-RT_I0]=i;
  cmp.internal_types[RT_F64-RT_I0]=f;
  cmp.internal_types[RT_U0-RT_I0]=u0;
}
Bool ExpressionEOF(CCmpCtrl *cc) { return cc->token==TK_EOF; }
I64 ExpressionCount(CCmpCtrl *cc) { return cc->ir->n_order-1; }
I64 ExpressionNode(CCmpCtrl *cc,I64 i,Bool want_bits) {
  CIRNode *node=cc->ir->node[cc->ir->order[i]];
  if(want_bits) return node->imm_i64;
  return node->type;
}
