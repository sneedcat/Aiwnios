"""Offline cross-export of the original HCRT terminal and statement routines."""
from pathlib import Path
import re

HERE=Path(__file__).resolve().parent
HOST='aiwnios/runtime/PromptHost'


def unit(root,work,chunk,replace_one):
    kt=(root/'Src/KTask.HC').read_bytes()
    cmain=(root/'Src/CMain.HC').read_bytes()
    misc=(root/'Src/CMisc.HC').read_bytes()
    # Keep ExeCmdLine's title handling, timing, call, and result publication.
    # Java's private-frame check stays intact: use guest heap for its output slot.
    execute=chunk(kt,b'I64 ExeCmdLine(',b'U0 SrvTaskCont(')
    execute=replace_one(execute,b'I64 res=0,type,',b'I64 *result_type=CAlloc(8);\n  I64 res=0,')
    execute=replace_one(execute,b'LexStmt2Bin(cc,&type,',b'LexStmt2Bin(cc,result_type,')
    execute=replace_one(execute,b'if (type==RT_I0)',b'if (*result_type==RT_I0)')
    execute=replace_one(execute,b'else if (type==RT_F64)',b'else if (*result_type==RT_F64)')
    execute=replace_one(execute,b'Free(machine_code);',b'PromptRelease(machine_code);')
    execute=replace_one(execute,b'Free(old_task_title);',b'Free(old_task_title);\n  Free(result_type);')
    # Preserve the actual statement parser and append-return logic. The only
    # compiler boundary is our managed replacement for the native COCCompile.
    stmt=replace_one(chunk(cmain,b'U8 *LexStmt2Bin(',b'CAOT *CmpJoin('),
                     b'COCCompile(cc,&size,NULL,_type)',b'PromptCompile(cc,_type)')
    prompt=misc[misc.index(b'U8 *CmdLinePmt()'):]
    chars=(root/'Src/StrA.HC').read_bytes()
    bits=re.search(rb'\bchar_bmp_white_space\[16\]\s*=\s*\{([^}]+)\}',chars)[1]
    import struct
    (work/'prompt-bitmap.bin').write_bytes(struct.pack('<16I',*(int(x.strip(),0) for x in bits.split(b','))))
    decl=b"""
extern U8 *PromptCompile(CCmpCtrl *cc,I64 *type);
extern U0 PromptRelease(U8 *code);
extern U0 AOTSwitchSection(CCmpCtrl *cc,I64 section);
extern U0 AOTStoreCodeBuf(CCmpCtrl *cc,U8 *src,I64 bytes);
"""
    return b'\n'.join([decl,stmt,execute,prompt,(HERE/'PromptState.HC').read_bytes()])


METHODS=('LexStmt2Bin','ExeCmdLine','CmdLinePmt','PromptStart','PromptStop','PromptAnswer')
IMPORTS={
    'PromptCompile':f'{HOST}.compileStatement:(JJ)J',
    'PromptRelease':f'{HOST}.releaseStatement:(J)V',
    'StrCpy':f'{HOST}.copyString:(JJ)J',
    'tS':f'{HOST}.seconds:()D',
    'GetStr':f'{HOST}.getStr:(JJJ)J',
    'DirCur':f'{HOST}.noDirectory:(JJ)J',
    'Print':f'{HOST}.print:(J[J)V',
    'AOTStoreCodeU8':f'{HOST}.rejectStore:(JJ)V',
    'AOTStoreCodeBuf':f'{HOST}.rejectBuffer:(JJJ)V',
}
