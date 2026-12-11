U0 PromptStart(CCmpCtrl *cc) { cc->flags|=CCF_CMD_LINE|CCF_PMT; }
U0 PromptStop(CCmpCtrl *cc) { cc->flags&=~CCF_PMT; }
I64 PromptAnswer(I64 field) {
  switch(field) {
  case 0: return sizeof(CTask);
  case 1: return Fs->answer;
  case 2: return Fs->answer_type;
  case 3: return Fs->answer_time(I64);
  case 4: return Fs->new_answer!=0;
  case 5: return ST_I64;
  case 6: return RT_I64;
  }
  return 0;
}
