"""Export the real guest graphics initialization and frame update path."""
import re
import subprocess
import sys
from pathlib import Path
from taskinit_full import ROOT, body

HOST = "aiwnios/runtime/HcrtGraphics"
HEAP = "aiwnios/runtime/DataHeap"
TASK = "aiwnios/runtime/HcrtTaskRuntime"
DISPLAY = "aiwnios/runtime/GuestDisplay"

DATA = {
    "gr": "graphics", "gr_palette_std": "stdPalette", "gr_cur_palette": "currentPalette",
    "sys_winmgr_task": "manager", "sys_task_being_scrn_updated": "drawingTask",
    "winmgr": "winmgr", "ode_alloced_factor": "odeFactor", "fp_set_std_palette": "setStdPalette",
}
CODE = {"PaletteSetStd": 0, "DCTransform": 4, "DCLighting": 5, "SCRoutine": 1}

DECLS = b"""
#define mp_cnt 1
#define PAUSE JvmGraphicsSpin;
extern U0 JvmGraphicsSpin();
extern I64 sys_semas[SEMA_SEMAS_NUM];
extern U0 (*fp_update_ctrls)(CTask *);

extern CCPU cpu_structs[64];
extern CWinMgrGlbls winmgr;
extern F64 ode_alloced_factor;
extern U0 (*fp_set_std_palette)();
extern CBGR48 gr_cur_palette[COLORS_NUM];
extern U0 __GrPaletteColorSet(I64,CBGR48);
extern I64 ScreenUpdateInProgress();
extern U0 UpdateScreen(U8 *,I64,I64,I64);
extern Bool GrUpdateScrn();
extern U0 GrSetTextBaseSize(I64,I64);
extern U0 GrUpdateTextModeText();
extern U0 DrawCtrls(CTask *task);
extern U0 DocUpdateTaskDocs(CTask *task);
extern U0 JvmUnsupportedOde(CTask *task);
U0 SCRoutine(I64 unused) { JvmUnsupportedOde(unused); }
extern U0 SpawnCore(U0(*fp)(I64),CCPU *,I64);
extern CTask *adam_task;
extern U0 DrawWindowNew();
extern I64 __GetTicksHP();
extern U0 WinMgrStart();
extern I64 WinMgrRenderFrame();
extern I64 JvmGraphicsExecute(U8 *);



"""


def strip_try(source, head, end):
    """Keep the original success body; absent kernel unwinding fails closed."""
    a = source.index(head)
    b = source.index(b"catch {", a)
    c = source.index(end, b)
    return source[:a] + source[a:b].replace(b"try {", b"{", 1).replace(b"try\n", b"\n", 1) + source[c:]


def prepare(binary, root, out, env):
    code = out / "GraphicsKernel.HC"
    checks = Path(__file__).with_name("GraphicsKernelChecks.HC").read_bytes()
    graphics = (ROOT / "Src/GrGlbls.HC").read_bytes().replace(b"} gr;",b"};\nextern CGrGlbls gr;")
    values = re.findall(rb"0x[0-9A-Fa-f]+", body("GrPalette.HC",b"public CBGR48 gr_palette_std",b"public CBGR48 gr_palette_gray"))
    if len(values) != 16:
        raise ValueError("Unexpected original VGA palette shape")
    pal_init = b"U0 GraphicsLoadPalette() {\n" + b"\n".join(
        b"gr_palette_std[%d]=%s;" % (i,n) for i,n in enumerate(values)) + b"\n}"
    screen = body("GrScrn.HC", b"U0 GrUpdateTaskODEs(", b"U0 GrFixZoomScale(")
    screen = strip_try(screen, b"  try\n    ODEsUpdate(", b"  sys_task_being_scrn_updated=NULL;")
    screen = strip_try(screen, b"  try {\n    if (!Bt(", b"  sys_task_being_scrn_updated=NULL;")
    screen = strip_try(screen, b"  try {\n    winmgr.ode_time", b"  winmgr.last_ode_time")
    screen = screen.replace(b"  CD3I64 saved_scroll;", b"  CD3I64 *saved_scroll=MAlloc(sizeof(CD3I64));")
    screen = screen.replace(b"task,&saved_scroll",b"task,saved_scroll").replace(
        b"WinScrollRestore(task,saved_scroll);",b"WinScrollRestore(task,saved_scroll);")
    screen = screen.replace(b"  sys_task_being_scrn_updated=NULL;\n}\n\nU0 GrUpdateTasks",
                            b"  Free(saved_scroll);\n  sys_task_being_scrn_updated=NULL;\n}\n\nU0 GrUpdateTasks")
    jobs = body("Job.HC",b"#define JOB_DONE",b"I64 PopUp(")
    jobs = jobs.replace(b"      try\n\t      tmpc->res=(*tmpc->addr)(tmpc->fun_arg);\n      catch\n\tFs->catch_except=TRUE;",
                        b"      tmpc->res=(*tmpc->addr)(tmpc->fun_arg);")
    jobs = jobs.replace(b"      try\n\t      tmpc->res=ExePrint(\"%s\",tmpc->aux_str);\n      catch\n\tFs->catch_except=TRUE;",
                        b"      tmpc->res=JvmGraphicsExecute(tmpc->aux_str);")
    if jobs.count(b"try") or b"JvmGraphicsExecute" not in jobs:
        raise ValueError("Original job exception boundaries changed")
    code.write_bytes(b"\n".join([
        DECLS,graphics,pal_init,
        body("FULL_PACKAGE.HC",b"U0 InitCPUs(",b"\nInitCPUs;"),
        (ROOT/"Src/CQue.HC").read_bytes(),
        body("Job.HC",b"U0 JobDel(",b"U0 JobQueDel("),
        body("Job.HC",b"U0 TaskRstAwaitingMsg(",b"CJob *TaskExe("),
        body("Job.HC",b"CJob *TaskMsg(",b"Bool JobResScan("),jobs,
        body("Message.HC",b"I64 ScanMsg(",b"I64 FlushMsgs("),
        body("KTask.HC",b"Bool Suspend(",b"\n}")+b"\n}\n",

        b"U0 ODEsUpdate(CTask *task) {"
        b"if(task->next_ode==&task->next_ode) task->last_ode_time=0;"
        b"else if(!Bt(&task->win_inhibit,WIf_SELF_ODE)) JvmUnsupportedOde(task);"
        b"}",
        b"extern F64 JvmGraphicsSeconds(); extern U0 GraphicsFixtureSetup();",
        b"U0 GraphicsInitManager(CTask *root) {"
        b"winmgr.fps=WINMGR_FPS;winmgr.ideal_refresh_tS=winmgr.last_refresh_tS=JvmGraphicsSeconds;"
        b"winmgr.t=CAlloc(sizeof(CWinMgrTimingGlbls));ode_alloced_factor=0.75;"
        b"GraphicsFixtureSetup;}",
        b"U0 GraphicsOpen() { DrawWindowNew; }",

        body("GrInitA.HC",b"U0 GrInit1(",b"\nGrInit1;"),
        body("GrInitB.HC",b"U0 GrSetUpTables(",b"\nGrInit2;"),
        body("GrPalette.HC",b"public U0 GrPaletteColorSet(",b"public CBGR48 gr_palette_std"),
        body("GrPalette.HC",b"public U0 GrPaletteSet("),
        body("GrDC.HC",b"#define\tGR_SCALE",b"#help_index \"Graphics/Device Contexts\""),
        body("GrDC.HC",b"public U0 DCFill(",b"public I64 DCSize("),
        body("GrAsm.HC",b"U0 GrRopEquU8NoClipping("),
        body("GrBitMap.HC",b"public Bool GrPlot0(",b"public I64 GrPeek0("),
        body("GrTextBase.HC",b"Bool TextChar(",b"Bool TextLenAttrStr("),
        body("GrTextBase.HC",b"public U0 TextBorder("),
        body("CtrlsA.HC",b"U0 DrawCtrls(",b"U0 DrawWinScroll("),
        body("Display.HC",b"U0 WinDerivedValsUpdate(",b"Bool WinInside("),
        body("Win.HC",b"public U0 WinScrollNull(",b"U0 DrawMs("),
        body("Win.HC",b"public Bool WinHorz(",b"public U0 WinTileHorz("),
        body("WinMgr.HC",b"I64 WinMgrRenderFrame(",b"I64 WinMgrSleep("),
        body("WinMgr.HC",b"U0 WinMgrStart(",b"U0 WinMgrTask("),
        body("KMisc.HC",b"F64 tS(",b"Bool Blink("),
        body("KTask.HC",b"U0 TaskDerivedValsUpdate(",b"I64 ExeCmdLine("),
        body("KMisc.HC",b"Bool Blink(",b"U0 SleepUntil("),
        body("KExcept.HC",b"Bool BreakLock(",b"\n//BreakUnlock"),
        body("KMath.HC",b"I64 ClampI64(",b"#ifdef BOOTSTRAP"),
        body("KMath.HC",b"I64 SqrI64(",b"public U0 R2P("),
        body("KMathB.HC",b"F64 Clamp(",b"U64 ClampU64("),
        body("KMathB.HC",b"I64 AbsI64(",b"\n}").split(b"\n}",1)[0]+b"\n}",
        body("KMathB.HC",b"#define LIN_CONGRUE_A",b"I32 RandI32("),
        body("KHashA.HC",b"I64 HashStr(",b"CHash **HashBucketFind("),
        body("KHashA.HC",b"U0 HashAdd(",b"extern U0 HashDel("),
        body("KHashB.HC",b"CHashTable *HashTableNew(",b"\nU0 HashDel("),
        body("KHashB.HC",b"I64 HashLstAdd(",b"I64 FramePtr("),
        body("KTask.HC",b"Bool TaskValidate(",b"\nI64 TaskInit(").split(b"\n}\n",1)[0]+b"\n}\n",
        screen, body("GrScrn.HC",b"U0 GrFixZoomScale(",b"U8 term_colors["),
        body("GrScrn.HC",b"Bool GrUpdateScrn("), checks,
    ]))
    methods = [
        "TaskMsg","TaskRstAwaitingMsg","JobDel","Suspend","JobRunOne","JobsHndlr",
        "ScanMsg","GraphicsJobsCheck","QueIns","QueRem","InitCPUs","SCRoutine","QueInit","GraphicsOpen","GraphicsInitManager","GraphicsFixtureSetup",
        "GraphicsLoadPalette","GrInit1","GrInit2","GrSetUpTables","WinZBufFill","WinZBufUpdate",
        "GrPaletteColorSet","GrPaletteColorGet","GrPaletteSet","PaletteSetStd",
        "Mat4x4MulXYZ","DCTransform","Mat4x4IdentEqu","Mat4x4NormSqr65536","DCLighting",
        "DCFill","DCRst","DCAlias","DCNew","DCDel","GrRopEquU8NoClipping","GrPlot0",
        "TextChar","TextLenStr","TextBorder","TextRect","DrawCtrls","WinDerivedValsUpdate",
        "WinScrollNull","WinScrollRestore","WinHorz","WinVert","WinMgrRenderFrame","WinMgrStart","tS","TaskDerivedValsUpdate","Blink","BreakLock","ClampI64","Clamp",
        "SqrI64","DistSqrI64","AbsI64","RandU16","HashStr","HashMix","HashIdx","HashFind",
        "HashSingleTableFind","HashAdd","HashTableNew","HashLstAdd","HashDefineLstAdd","TaskValidate",
        "ODEsUpdate","GrUpdateTaskODEs","GrUpdateTaskWin","GrUpdateTasks","GrFixZoomScale","GrZoomInScrn",
        "GrUpdateTextBG","GrUpdateTextFG","DCBlotColor8","GrUpdateScrn",
        "GraphicsBytes","GraphicsInspect","GraphicsWriteSample","GraphicsSpawnedSetup","GraphicsSpawnedCleanup",
    ]
    imports = {
        "CAlloc":f"{HEAP}.calloc:(JJ)J","MAlloc":f"{HEAP}.malloc:(JJ)J",
        "Free":f"{HOST}.free:(J)V","MemSet":f"{HOST}.memSet:(JJJ)J",
        "MemSetU16":f"{HOST}.memSetU16:(JJJ)J","MemSetU32":f"{HOST}.memSetU32:(JJJ)J",
        "MemCpy":f"{HOST}.memCpy:(JJJ)J","StrCmp":f"{HOST}.strCmp:(JJ)J",
        "StrNew":"aiwnios/runtime/GuestStrings.strNew:(JJ)J",
        "DefineLstLoad":f"{HOST}.defineList:(JJ)J","BreakUnlock":f"{TASK}.breakUnlock:(J)J",
        "Spawn":"aiwnios/runtime/HcrtDynamicSpawn.spawn:(JJJJJJJ)J",
        "Yield":"aiwnios/runtime/GuestScheduler.yieldTask:()V",
        "Exit":f"{HOST}.unsupportedExit:()V",
        "JvmGraphicsExecute":f"{HOST}.unsupportedCommand:(J)J",
        "JvmGraphicsSpin":f"{HOST}.pause:()V","JvmGraphicsSeconds":f"{HOST}.seconds:()D",
        "DrawWindowNew":f"{DISPLAY}.drawWindowNew:()V","__GetTicksHP":"aiwnios/runtime/GuestHostIO.ticksMicros:()J",
        "SpawnCore":f"{HOST}.unsupportedCpu:(JJJ)V","throw":f"{HOST}.fail:(JJ)V",
        "IsCmdLineMode2":f"{HOST}.isCmdLineMode2:()J",
        "TermSize":f"{HOST}.termSize:(JJ)V@3","GrUpdateTextModeText":f"{HOST}.textMode:()V",
        "GrSetTextBaseSize":f"{HOST}.setTerminalSize:(JJ)V",
        "ScreenUpdateInProgress":f"{DISPLAY}.screenUpdateInProgress:()J",
        "UpdateScreen":f"{DISPLAY}.updateScreen:(JJJJ)V","__GrPaletteColorSet":f"{DISPLAY}.paletteColorSet:(JJ)V",
        "IsValidPtr":f"{HOST}.isValidPtr:(J)J","LowPass1":f"{HOST}.lowPass:(DDDD)D",
        "JvmUnsupportedOde":f"{HOST}.unsupportedOde:(J)V","DocUpdateTaskDocs":f"{HOST}.unsupportedDocument:(J)V",
    }
    data = {n:f"{HOST}.{m}:()J" for n,m in DATA.items()}
    data.update(sys_semas="aiwnios/runtime/HcrtKernel.semas:()J",
                scrncast="aiwnios/runtime/HcrtKernel.screencast:()J",
                fp_update_ctrls="aiwnios/runtime/HcrtKernel.ctrls:()J",
                cnts=f"{HOST}.counts:()J",sys_focus_task=f"{HOST}.focus:()J",
                text=f"{TASK}.text:()J",adam_task="aiwnios/runtime/HcrtCompilerStartup.adamField:()J",
                target_fps=f"{HOST}.targetFps:()J",cpu_structs=f"{HOST}.cpu:()J")
    callbacks = {n:f"{HOST}.{n}:()J" for n in CODE}
    opts = [word for flag, imports in (("--import",imports),("--data-import",data),("--code-address",callbacks))
            for n,m in imports.items() for word in (flag,f"{n}={m}")]
    subprocess.run([sys.executable, ROOT/"tools/holyc-to-jvm.py", "--unsafe","--module",
                    "--managed-indirect","DrawCtrls,GrUpdateTaskWin,GrUpdateScrn,TaskDerivedValsUpdate,JobRunOne",*opts,
                    binary,root,code,",".join(methods),out/"HcrtCompiledGraphics.class"],
                   env=env,check=True,timeout=60)


def reference(binary, root, env):
    import hashlib
    script = root / "GraphicsOracle.HC"
    script.write_bytes(body("Job.HC",b"CJob *TaskMsg(",b"Bool JobResScan(")+body("WinMgr.HC",b"U0 WinMgrStart(",b"U0 WinMgrTask(")+
        body("WinMgr.HC",b"I64 WinMgrRenderFrame(",b"I64 WinMgrSleep(")+
        Path(__file__).with_name("GraphicsKernelChecks.HC").read_bytes() + b'''
InitCPUs;
GrInit1;
GrInit2;
GrSetUpTables;
GraphicsFixtureSetup;
DrawWindowNew;
PaletteSetStd;
GraphicsWriteSample;
WinMgrRenderFrame;
FileWrite("GraphicsFrameA.bin",gr.scrn_image->body,640*480);
KBCb('f',Char2ScanCode('f')|SCF_ALT|SCF_CTRL);
CheckForKBData;
GraphicsWriteSample;
WinMgrRenderFrame;
FileWrite("GraphicsFrameB.bin",gr.scrn_image->body,640*480);
I64 i;
"boot-graphics-jobs %d\\n", GraphicsJobsCheck;
for(i=0;i<9;i++) "boot-graphics %d %d\\n", i, GraphicsInspect(i);
ExitAiwnios(0);
''')
    run = subprocess.run([binary,"-F","-dc",script.name],cwd=root,env=env,
                         capture_output=True,text=True,check=True,timeout=60)
    jobs = re.findall(r"^boot-graphics-jobs [^\r\n]+$",run.stdout,re.M)
    if jobs != ["boot-graphics-jobs 5"]:
        raise ValueError(f"Native TaskMsg did not restore its lock and deliver both events: {jobs!r}")
    values = re.findall(r"^boot-graphics [^\r\n]+$",run.stdout,re.M)
    if len(values) != 9:
        raise ValueError(f"Native reference did not execute real graphics startup:\n{run.stdout[-2000:]}")
    frames = [(root / f"GraphicsFrame{s}.bin").read_bytes() for s in ("A","B")]
    if any(len(frame) != 640*480 for frame in frames) or frames[0] == frames[1]:
        raise ValueError("Native oracle did not render two distinct 640×480 images")
    return [f"boot-graphics-frame {i} {hashlib.sha256(frame).hexdigest()}"
            for i,frame in enumerate(frames)] + values + jobs
