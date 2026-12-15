U0 TinkProbeSleeper(U8 *) {
  Sleep(30000);
}

Bool TinkCompatSmoke() {
  CTask *task;
  I64 n,value;
  Bool found;
  if (!HashFind("FindTaskByTitle",adam_task->hash_table,HTT_FUN))
    return FALSE;
  task=Spawn(&TinkProbeSleeper,NULL,"TinkCompat sleeper");
  if (!task) return FALSE;
  found=FindTaskByTitle("TinkCompat sleeper")==task;
  Kill(task);
  if (!found || FindTaskByTitle("TinkCompat sleeper"))
    return FALSE;
  if (FindTaskByTitle(Fs->task_title) || FindTaskByTitle(Fs->task_title,TRUE)!=Fs)
    return FALSE;
  if (!IsFileZorNotZ("T:/Unpacked.txt") || !IsFileZorNotZ("T:/Unpacked.txt.Z")
      || !IsFileZorNotZ("T:/Packed.txt.Z") || !IsFileZorNotZ("T:/Packed.txt")
      || IsFileZorNotZ("T:/Absent.txt"))
    return FALSE;
  if (RandRange(12,12)!=12) return FALSE;
  for (n=0;n<64;n++) {
    value=RandRange(-4,7);
    if (value<-4 || value>7) return FALSE;
  }
  return TRUE;
}

Bool TinkCompatDoc() {
  CDoc *doc=DocNew;
  U8 *line;
  Bool okay;
  DocPrint(doc,"alpha\nbeta\nalpha again\n");
  okay=DocComment(doc,"alpha","//")==2;
  line=DocScanLine(doc,doc->head.next);
  okay=okay && !StrCmp(line,"//alpha");
  Free(line);
  okay=okay && DocUnComment(doc,"alpha","//")==2;
  line=DocScanLine(doc,doc->head.next);
  okay=okay && !StrCmp(line,"alpha");
  Free(line);
  DocDel(doc);
  return okay;
}

Bool TinkCompatWave() {
  CSndWaveCtrl *wave=SndWaveCtrlNew(8000,16,1);
  I16 *pcm=CAlloc(2*256);
  I64 n,positive=0,negative=0,crossings=0;
  SndWaveAddBuf(wave,pcm,256,440.0,WF_SINE,1.0);
  for (n=0;n<256;n++) {
    if (pcm[n]>0) positive++;
    if (pcm[n]<0) negative++;
    if (n && pcm[n]>=0 && pcm[n-1]<0) crossings++;
  }
  SndWaveCtrlDel(wave);
  Free(pcm);
  return positive>110 && negative>110 && crossings>=13 && crossings<=15;
}

Bool TinkCompatArrays() {
  I64 *data=NULL,*prior,stack_data[3];
  Bool okay;
  stack_data[0]=12; stack_data[1]=13; stack_data[2]=14;
  if (!ArrayCAlloc(&data,3)) return FALSE;
  okay=!data[0] && !data[2] && ArraySize(data)>=3;
  data[0]=42;
  data[2]=81;
  okay=okay && ArrayReAlloc(&data,17) && data[0]==42 && data[2]==81;
  okay=okay && ArraySize(data)>=17 && ArrayReAlloc(&data,1) && data[0]==42;
  prior=data;
  okay=okay && !ArrayReAlloc(&data,0) && data==prior && data[0]==42;
  okay=okay && !ArrayReAlloc(&data,I64_MAX) && data==prior && data[0]==42;
  Free(data);
  ArrayZero(stack_data,3);
  return okay && !stack_data[0] && !stack_data[2];
}

CPURep(TRUE);
if (TinkCompatSmoke && TinkCompatDoc && TinkCompatWave && TinkCompatArrays)
  "TINK_DESKTOP_COMPAT_PASS\n";
else
  "TINK_DESKTOP_COMPAT_FAIL\n";
