"""Export real plaintext DolDoc structure, edit, recalculation and saving."""
import hashlib
import re
import subprocess
import sys
from pathlib import Path
from taskinit_full import ROOT, body

HOST = "aiwnios/runtime/HcrtDolDoc"
HEAP = "aiwnios/runtime/DataHeap"
DOCS = Path(__file__).with_name("DolDocChecks.HC")

def export(binary, root, out, env):
    code = out/"DolDoc.HC"
    write=body("DocFile.HC",b"public Bool DocWrite(",b'#help_index "DolDoc"')
    write=write.replace(b"I64 size;", b"I64 *size;").replace(b"buf=DocSave(doc,&size);",
        b"size=CAlloc(sizeof(I64));\n  buf=DocSave(doc,size);")
    write=write.replace(b"buf,size,0",b"buf,*size,0").replace(b"  Free(buf);",b"  Free(size); Free(buf);")
    put=body("DocPutS.HC",b"CDocEntry *DocPutS(",b"public CDocEntry *DocPrint(")
    docnew=body("DocNew.HC",b"public CDoc *DocNew(")
    recalc=body("DocRecalc.HC",b"I64 DocWordWrapDel(")
    index=recalc.index(b"public Bool DocRecalc(")
    main=recalc[index:]
    main=main.replace(b"i,ii,j,k,x,x0,y,y0",b"i,ii,j,x0,y0")
    main=main.replace(b"col2,best_col=0,best_d",b"col2,best_d").replace(b",*best_doc_e,",b",").replace(b",buf[STR_LEN]",b"")
    main=re.sub(rb'(?<![\w>\.])\b(best_doc_e|best_col|x|y|k|buf)\b',rb'jvm_state->\1',main)
    # Keep the original text, line, and tab logic. Full rich layout exceeds
    # the JVM method limit; traversing any omitted entry is an explicit error.
    cases=main.index(b"      case DOCT_HEX_ED:")
    after_hex=main.index(b"      case DOCT_NEW_LINE:",cases)
    main=main[:cases]+main[after_hex:]
    other=main.index(b"      case DOCT_PAGE_BREAK:")
    end=main.index(b"      default:",main.index(b"      case DOCT_TYPES_NUM-1:",other))
    tail=main.index(b"\n    }",end)
    main=main[:other]+b"      default: JvmUnsupportedDocLayout; break;"+main[tail:]
    # The validated normal calculation neither scrolls nor paints a cursor.
    cursor=main.index(b"    if (recalc_flags&RECALCF_HAS_CURSOR) {",
                      main.index(b"    doc->line=doc->y+1;"))
    merge=main.index(b"  if (!same_win) {",main.index(b"  //LOOK HERE",cursor))
    main=main[:cursor]+b"  }\n"+main[merge:]
    main=main.replace(b"  win_task=doc->win_task;",b"""  if (!(doc->flags & (DOCF_PLAIN_TEXT|DOCF_PLAIN_TEXT_TABS)) ||
      !(doc->flags & DOCF_NO_CURSOR) || recalc_flags!=RECALCt_NORMAL)
    JvmUnsupportedDocLayout;
  win_task=doc->win_task;""",1)
    main=main.replace(b"  win_task=doc->win_task;",b"  CJvmDocRecalcScratch *jvm_state=CAlloc(sizeof(CJvmDocRecalcScratch));\n  win_task=doc->win_task;",1)
    main=main.replace(b"  return TRUE;",b"  Free(jvm_state);\n  return TRUE;")
    main=main.replace(b'MStrPrint("<%d>",doc_e->bin_num)',b'JvmUnsupportedDocString')
    main=re.sub(rb'StrPrint\(jvm_state->buf,"[^"]+",[^;\n]+\);',b'JvmUnsupportedDocLayout;',main)
    if b"StrPrint(" in main or b"return TRUE;" not in main:
        raise ValueError("Unexpected rich formatter or return")
    recalc=(recalc[:index]+b"class CJvmDocRecalcScratch { I64 x,y,k,best_col; CDocEntry *best_doc_e; U8 buf[STR_LEN]; };\n"+
            main)
    doc_globs = body("MakeDoc.HC",b"public class CDolDocGlbls",b"MemSet(&doldoc").replace(
        b"} doldoc;",b"};\nextern CDolDocGlbls doldoc;")
    gr_globs=(ROOT/"Src/GrGlbls.HC").read_bytes().replace(b"} gr;",b"};\nextern CGrGlbls gr;")
    bitmaps=("zero_cr_nl_cursor","zero_tab_cr_nl_cursor","zero_tab_cr_nl_cursor_dollar",
             "displayable","white_space","safe_dollar")
    def bitmap_words(name):
        values=re.findall(rb"0x[0-9A-Fa-f]+|\b\d+\b",body("StrA.HC",f"  char_bmp_{name}[16]=".encode(),b"},"))[1:]
        if len(values)!=16:
            raise ValueError(f"Unexpected size of source bitmap {name}: {values!r}")
        return b"\n".join(f"char_bmp_{name}[{i}]=".encode()+value+b";" for i,value in enumerate(values))
    bmp=b"U0 JvmDocBitmaps() {\n"+b"\n".join(bitmap_words(n) for n in bitmaps)+b"\n}"
    code.write_bytes(b"\n".join([
        b"extern CBlkDevGlbls blkdev; extern I64 __GetTicks();\n",
        doc_globs,gr_globs,bmp,
        body("StrA.HC",b"U8 *StrUtil(",b"U8 *StrFirstOcc("),
        b"extern CWinMgrGlbls winmgr;\n",
        (ROOT/"Src/CQue.HC").read_bytes(),
        body("KMisc.HC",b"Bool LBEqu(",b"U16 EndianU16("),
        body("KExcept.HC",b"Bool BreakLock(",b"\n//BreakUnlock"),
        body("DocNew.HC",b"public Bool DocLock(",b"public I64 DocEntrySize("),
        body("DocNew.HC",b"U0 DocUndoDel(",b"U0 DocUndoCntSet("),
        body("DocNew.HC",b"U0 DocRemSoftNewLines(",b"public I64 DocSize("),
        b"extern I64 JvmUnsupportedLink(CDoc *,CDocEntry *);"
        b"extern U8 *JvmUnsupportedDocString(); extern U0 JvmUnsupportedDocLayout();"
        b"I64 EdLeftClickLink(CDoc *doc,CDocEntry *entry) {return JvmUnsupportedLink(doc,entry);}",
        docnew,put,write,recalc,
        body("DocFile.HC",b"public U8 *DocSave(",b"public Bool DocWrite("),
        body("DocDblBuf.HC",b"public CDoc *DocPut(",b"public CDoc *DocDisplay("),
        body("DocForm.HC",b"U0 DocFormFwd(",b"U0 DocDataFmt("),
        body("DocRecalcLib.HC",b"public U0 DocTop(",b"public U0 DocCenter("),
        DOCS.read_bytes(),
    ]))
    methods = [
        "QueIns","QueInsRev","QueRem","QueInit","LBEqu","DocLock","DocUnlock","IsEditableText",
        "DocEntryNewBase","DocEntryNewTag","DocEntryDel","DocUndoDel","DocRemSoftNewLines","DocInsEntry",
        "DocRst","DocDel","DocNew","DocPutS","DocWrite","DocSave","DocPut","DocFormFwd","DocFormBwd",
        "DocTop","EdLeftClickLink","DocRecalc","DocWordWrapDel","DocRecalcXY","DocSplitTag","DocWordWrapAdd","DocTmpAttr",
        "JvmDocLayout","JvmDocExercise","JvmDocBitmaps","JvmDocDefaults","StrUtil","BreakLock",
    ]
    imports={
        "CAlloc":f"{HEAP}.calloc:(JJ)J","MAlloc":f"{HEAP}.malloc:(JJ)J",
        "Free":f"{HOST}.free:(J)V","MemCpy":f"{HOST}.copy:(JJJ)J",
        "StrLen":f"{HOST}.length:(J)J","StrCmp":f"{HOST}.compare:(JJ)J",
        "StrCpy":f"{HOST}.stringCopy:(JJ)J",
        "StrNew":"aiwnios/runtime/GuestStrings.strNew:(JJ)J",
        "BreakUnlock":"aiwnios/runtime/HcrtTaskRuntime.breakUnlock:(J)J",
        "Yield":"aiwnios/runtime/GuestScheduler.yieldTask:()V",
        "IsCmdLineMode":f"{HOST}.isCmdLineMode:()J","PutS2":"aiwnios/runtime/GuestHostIO.putS:(J)V",
        "__GetTicks":"aiwnios/runtime/GuestHostIO.ticksMillis:()J",
        "tS":f"{HOST}.seconds:()D","Blink":"HcrtCompiledGraphics.Blink:(D)J",
        "JvmUnsupportedLink":f"{HOST}.unsupportedLink:(JJ)J",
        "FileWrite":f"{HOST}.write:(JJJJJ)J",
        "TextBorder":"HcrtCompiledGraphics.TextBorder:(JJJJJJJ)V",
        "TextChar":"HcrtCompiledGraphics.TextChar:(JJJJJ)J",
        "WinHorz":"HcrtCompiledGraphics.WinHorz:(JJJ)J","WinVert":"HcrtCompiledGraphics.WinVert:(JJJ)J",
        "DCAlias":"HcrtCompiledGraphics.DCAlias:(JJ)J","DCDel":"HcrtCompiledGraphics.DCDel:(J)V",
        "DCRst":"HcrtCompiledGraphics.DCRst:(J)V",
    }
    # Closed branches for markup, sprites, data binds, complete editor UI and forms.
    unbound = {
        "DocBinDel":(2,"V"),"DocBinsValidate":(1,"V"),"PrsDollarCmd":(2,"J"),
        "DocForm":(5,"J"),"Doc2PlainText":(2,"J"),"DocBorderLstDraw":(1,"V"),
        "DocCharDist":(3,"J"),"DocDataFmt":(3,"V"),"DocDelToEntry":(3,"V"),
        "MusicSettingsRst":(0,"V"),"DocDelToNum":(2,"V"),"DocHighlight":(4,"J"),"FilesFindMatch":(3,"J"),"Sprite3":(6,"V"),
        "DCDepthBufAlloc":(1,"J"),"SpriteTypeMask":(1,"J"), "DocBinFindNum":(2,"J"),
    }
    imports.update({name:f"{HOST}.unsupported{arity}{result}:({'J'*arity}){result}"
                    for name,(arity,result) in unbound.items()})
    imports.update({
        "MAllocIdent":f"{HOST}.cloneAllocation:(JJ)J",
        "StrOcc":f"{HOST}.occurrences:(JJ)J",
        "Spaces2Tabs":f"{HOST}.unsupported2J:(JJ)J","TextLenAttr":f"{HOST}.unsupported5J:(JJJJJ)J",
        "TextLenAttrStr":f"{HOST}.unsupported5J:(JJJJJ)J",
        "TextLenStr":"HcrtCompiledGraphics.TextLenStr:(JJJJJJ)J",
        "HashFind":"HcrtCompiledGraphics.HashFind:(JJJJ)J",
        "JvmUnsupportedDocString":f"{HOST}.unsupported0J:()J",
        "JvmUnsupportedDocLayout":f"{HOST}.unsupported0V:()V",
        "Mat4x4RotX":f"{HOST}.unsupportedJD:(JD)J","Mat4x4RotY":f"{HOST}.unsupportedJD:(JD)J",
        "Mat4x4RotZ":f"{HOST}.unsupportedJD:(JD)J",
        "Mat4x4IdentEqu":"HcrtCompiledGraphics.Mat4x4IdentEqu:(J)J",
    })
    data={n:f"{HOST}.{m}:()J" for n,m in {
        "doldoc":"docState","gr":"graphics","winmgr":"winmgr","cnts":"counts","blkdev":"blkdev",
        "text":"text",
    }.items()}
    data.update(music="aiwnios/runtime/HcrtGraphics.music:()J",
                sys_focus_task="aiwnios/runtime/HcrtGraphics.focus:()J")
    data.update({f"char_bmp_{n}":f"{HOST}.bitmap{i}:()J" for i,n in enumerate(bitmaps)})
    address={"EdLeftClickLink":f"{HOST}.leftClick:()J"}
    opts=[word for flag,items in (("--import",imports),("--data-import",data),("--code-address",address))
          for n,m in items.items() for word in (flag,f"{n}={m}")]
    subprocess.run([sys.executable,ROOT/"tools/holyc-to-jvm.py","--module","--unsafe","--managed-indirect","DocRecalc",*opts,
                    binary,root,code,",".join(methods),out/"HcrtCompiledDolDoc.class"],
                    env=env,check=True,timeout=60)


def reference(binary,root,env):
    script=root/"DolDocNativeOracle.HC"
    script.write_bytes(Path(__file__).with_name(script.name).read_bytes())
    run=subprocess.run([binary,"-F","-dc",script.name],cwd=root,env=env,capture_output=True,
                       encoding="utf-8",check=True,timeout=60)
    if "Native DolDoc write 1" not in run.stdout.splitlines():
        raise ValueError(f"Native DolDoc write failed: {run.stdout[-2000:]}")
    data=(root/"DolDocSaved.txt").read_bytes()
    if data!=b"al(EDIT)pha $$ literal\nbeta\tsecond\n":
        raise ValueError(f"Unexpected native DocWrite content: {data!r}")
    return f"boot-doldoc-write {len(data)} {hashlib.sha256(data).hexdigest()}"
