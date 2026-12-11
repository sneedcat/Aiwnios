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
    "winmgr": "winmgr", "old_ms": "oldMouse", "jvm_single_ms": "clickOrigin",
    "music": "music", "ac": "autoComplete", "sys_cur_submenu_entry": "menuEntry", "ode_alloced_factor": "odeFactor", "fp_set_std_palette": "setStdPalette",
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
extern I64 __GetTicks();
extern CMsStateGlbls old_ms;
extern CD3I64 jvm_single_ms;
extern U0 CheckForKBData();
extern U0 JvmUnsupportedMedia();
extern U0 JvmDesktopPoll();
extern U0 GraphicsWriteSample();
extern I64 JvmGraphicsMax(I64,I64);
extern CMenuEntry *sys_cur_submenu_entry;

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
    pointer = body("WinMgr.HC",b"I64 WinQueIPMsgs(",b"U0 WinCalcIdles(")
    # Give the function-local static its own bounded cell in the live JVM image.
    pointer = pointer.replace(b"  static CD3I64 single_ms={0,0,0};\n",b"").replace(b"single_ms",b"jvm_single_ms")
    wm_sleep = body("WinMgr.HC",b"I64 WinMgrSleep(",b"CDoc *WinCursorPosSet(")
    # Idle media contributes no output. Reject active media instead of skipping it.
    a = wm_sleep.index(b"    if (scrncast.record")
    b = wm_sleep.index(b"    winmgr.updates++;",a)
    wm_sleep = wm_sleep[:a]+(
        b"    if (scrncast.record || scrncast.dc || music.cur_song || music.cur_song_task) JvmUnsupportedMedia();\n"
    )+wm_sleep[b:]
    wm_sleep=wm_sleep.replace(b"  CheckForKBData;",b"  JvmDesktopPoll;\n  CheckForKBData;")
    # Render the differential sample as HolyC before the original frame call.
    wm_sleep=wm_sleep.replace(b"    timeout_val=WinMgrRenderFrame;",
                              b"    GraphicsWriteSample;\n    timeout_val=WinMgrRenderFrame;")
    wm_task=body("WinMgr.HC",b"U0 WinMgrTaskLoop(",b"U0 WinMgrTask(")
    # Managed errors leave the worker and are never masked as a guest Beep.
    wm_task=wm_task.replace(b"    try {\n",b"    {\n",1)
    wm_task=wm_task.replace(
        b"    } catch {\n      Beep;\n      Fs->catch_except=TRUE;\n      task=Fs;\n    }\n",b"    }\n",1)
    wm_task=wm_task.replace(b"      if (0) //TODO TRUE?\n\tTaskKillDying;\n",b"")
    if b"try {" in wm_task or b"} catch" in wm_task: raise ValueError("Unexpected WinMgrTask catch")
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
        b"winmgr.t=CAlloc(sizeof(CWinMgrTimingGlbls));"
        b"winmgr.t->last_calc_idle_time=winmgr.last_refresh_tS;ode_alloced_factor=0.75;"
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
        body("Display.HC",b"Bool WinInside(",b"\n}")+b"\n}\n",
        body("Win.HC",b"public U0 WinScrollNull(",b"U0 DrawMs("),
        body("Win.HC",b"public Bool WinHorz(",b"public U0 WinTileHorz("),
        pointer,wm_sleep,wm_task,
        body("WinMgr.HC",b"CDoc *WinCursorPosSet(",b"U0 WinMgrStart("),
        body("Win.HC",b"I64 WinOnTopWindows(",b"public Bool WinHorz("),
        body("Sched.HC",b"U0 TaskQueIns(",b"U0 TaskQueInsChild("),
        body("DocDblBuf.HC",b"public CDoc *DocPut(",b"public CDoc *DocDblBufStart("),
        body("DocNew.HC",b"public Bool DocLock(",b"Bool IsEditableText("),
        body("Menu.HC",b"CTask *MenuTask(",b"CMenuEntry *sys_cur_submenu_entry=NULL;"),
        body("Menu.HC",b"I64 MenuEntryWidth(",b"public CMenu *MenuPush(").replace(b"MaxI64(",b"JvmGraphicsMax("),
        body("WinMgr.HC",b"U0 WinCalcIdles(",b"I64 WinMgrSleep("),
        body("Win.HC",b"U0 WinMsUpdate(",b"I64 WinOnTopWindows("),
        body("Keyboard.HC",b"I64 KbdMsgsQue(",b"I64 KbdMsEvtTime("),
        body("KDataTypes.HC",b"U0 FifoI64Flush(",b"I64 FifoI64Cnt("),
        body("CtrlsA.HC",b"Bool CtrlInsideRect(",b"U0 DrawCtrls("),
        body("KMisc.HC",b"U0 SleepUntil(",b"U0 Sleep("),
        body("WinMgr.HC",b"U0 WinMgrStart(",b"U0 WinMgrTaskLoop("),
        body("KMisc.HC",b"F64 tS(",b"Bool Blink("),
        body("KTask.HC",b"U0 TaskDerivedValsUpdate(",b"I64 ExeCmdLine("),
        body("KMisc.HC",b"Bool Blink(",b"U0 SleepUntil("),
        body("KMisc.HC",b"Bool LBEqu(",b"U16 EndianU16("),
        body("KExcept.HC",b"Bool BreakLock(",b"\n//BreakUnlock"),
        body("KMath.HC",b"I64 ClampI64(",b"#ifdef BOOTSTRAP"),
        body("KMath.HC",b"I64 SqrI64(",b"public U0 R2P("),
        body("KMathB.HC",b"F64 Clamp(",b"U64 ClampU64("),
        body("KMathB.HC",b"F64 Max(",b"/*F64 Pow10I64("),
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
        "WinScrollNull","WinScrollRestore","WinHorz","WinVert","WinMgrRenderFrame","WinMgrStart",
        "WinMgrSleep","WinCalcIdles","WinQueIPMsgs","WinMsUpdate","WinRefocus","WinMgrTaskLoop",
        "WinInside","WinCursorPosSet","WinKeyNavMenu","WinOnTopWindows","WinToTop",
        "TaskQueIns","TaskQueRem","DocPut","DocDisplay","DocLock","DocUnlock","LBEqu","MenuTask","MenuEntryWidth",
        "KbdMsgsQue","FifoI64Flush","CtrlInsideRect","CtrlInside","SleepUntil","GrScaleZoom","tS","TaskDerivedValsUpdate","Blink","BreakLock","ClampI64","Clamp",
        "Max","SqrI64","DistSqrI64","AbsI64","RandU16","HashStr","HashMix","HashIdx","HashFind",
        "HashSingleTableFind","HashAdd","HashTableNew","HashLstAdd","HashDefineLstAdd","TaskValidate",
        "ODEsUpdate","GrUpdateTaskODEs","GrUpdateTaskWin","GrUpdateTasks","GrFixZoomScale","GrZoomInScrn",
        "GrUpdateTextBG","GrUpdateTextFG","DCBlotColor8","GrUpdateScrn",
        "GraphicsBytes","GraphicsInspect","GraphicsWriteSample","GraphicsSpawnedSetup","GraphicsSpawnedCleanup","GraphicsInitOldMouse","GraphicsDrainJobs",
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
        "DrawWindowNew":f"{DISPLAY}.drawWindowNew:()V","__GetTicks":"aiwnios/runtime/GuestHostIO.ticksMillis:()J",
        "CheckForKBData":"aiwnios/runtime/HcrtKeyboard.checkForKbData:()V",
        "ScanCode2Char":"aiwnios/runtime/HcrtKeyboard.decode:(J)J",
        "FifoI64Rem":"aiwnios/runtime/HcrtKeyboard.fifoRemove:(JJ)J@2",
        "MsUpdate":"aiwnios/runtime/HcrtMouse.applyPosition:(JJJJJ)V",
        "JvmUnsupportedMedia":f"{HOST}.unsupportedMedia:()V","JvmDesktopPoll":f"{HOST}.desktopPoll:()V",
        "JvmGraphicsMax":"java/lang/Math.max:(JJ)J","StrLen":f"{HOST}.strLen:(J)J","DocRecalc":f"{HOST}.unsupportedRecalc:(JJ)J",
        "Kill":f"{HOST}.unsupportedKill:(JJJ)J",
        "__GetTicksHP":"aiwnios/runtime/GuestHostIO.ticksMicros:()J",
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
                ms="aiwnios/runtime/HcrtMouse.mouse:()J",ms_last="aiwnios/runtime/HcrtMouse.last:()J",
                ms_hard="aiwnios/runtime/HcrtMouse.hardware:()J",
                kbd="aiwnios/runtime/HcrtKeyboard.keyboard:()J",
                fp_update_ctrls="aiwnios/runtime/HcrtKernel.ctrls:()J",
                cnts=f"{HOST}.counts:()J",sys_focus_task=f"{HOST}.focus:()J",
                text=f"{TASK}.text:()J",adam_task=f"{HOST}.adamField:()J",
                target_fps=f"{HOST}.targetFps:()J",cpu_structs=f"{HOST}.cpu:()J")
    callbacks = {n:f"{HOST}.{n}:()J" for n in CODE}
    opts = [word for flag, imports in (("--import",imports),("--data-import",data),("--code-address",callbacks))
            for n,m in imports.items() for word in (flag,f"{n}={m}")]
    subprocess.run([sys.executable, ROOT/"tools/holyc-to-jvm.py", "--unsafe","--module",
                    "--managed-indirect","DrawCtrls,GrUpdateTaskWin,GrUpdateScrn,TaskDerivedValsUpdate,JobRunOne,CtrlInside,WinMgrTaskLoop",*opts,
                    binary,root,code,",".join(methods),out/"HcrtCompiledGraphics.class"],
                   env=env,check=True,timeout=60)


def reference(binary, root, env):
    import hashlib
    script = root / "GraphicsOracle.HC"
    script.write_bytes(body("Job.HC",b"CJob *TaskMsg(",b"Bool JobResScan(")+body("WinMgr.HC",b"U0 WinMgrStart(",b"U0 WinMgrTaskLoop(")+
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
