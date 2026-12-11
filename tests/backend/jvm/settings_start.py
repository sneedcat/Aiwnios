"""Export the original HolyC application settings stack and window helpers."""
from pathlib import Path
import subprocess
import sys
from taskinit_full import ROOT, body

HOST = "aiwnios/runtime/HcrtGraphics"
IO = "aiwnios/runtime/GuestHostIO"
GFX = "HcrtCompiledGraphics"
HEAP = "aiwnios/runtime/DataHeap"
TASK = "aiwnios/runtime/HcrtTaskRuntime"


def prepare(binary, root, out, env):
    src = out / "GameSettings.HC"
    src.write_bytes(b"\n".join((
        b"""extern CAutoCompleteGlbls ac;
extern CWinMgrGlbls winmgr;
extern CTask *sys_winmgr_task;
extern U64 sys_semas[SEMA_SEMAS_NUM];
extern U0 JvmUnboundAutoComplete();
Bool AutoComplete(Bool val=OFF) {
  if(val || TaskValidate(ac.task)) JvmUnboundAutoComplete;
  return FALSE;
}
""",
        body("TaskSettings.HC",b"public CTaskSettings *SettingsPush("),
        body("KMisc.HC",b"F64 Ona2Freq(",b"Bool ScrnCast("),
        body("GrPalette.HC",b"public U0 GrPaletteGet(",b"public U0 GrPaletteSet("),
        body("Win.HC",b"public Bool WinBorder(",b"\n}\n")+b"\n}\n",
        body("WinMgr.HC",b"public U0 Refresh(",b"I64 WinQueIPMsgs("),
        Path(__file__).with_name("GameSettingsCheck.HC").read_bytes(),
    )))
    imports = {
        "TaskValidate":f"{GFX}.TaskValidate:(J)J", "Suspend":f"{HOST}.settingsSuspend:(JJ)J",
        "Kill":f"{HOST}.settingsKill:(JJJ)J", "IsCmdLineMode":f"{HOST}.settingsCmdLine:()J",
        "CAlloc":f"{HEAP}.calloc:(JJ)J","Free":f"{HOST}.free:(J)V",
        "DirCur":f"{IO}.saveDirectory:(JJ)J", "Cd":f"{IO}.restoreDirectory:(JJ)J",
        "DocPut":f"{GFX}.DocPut:(J)J", "GrPaletteSet":f"{GFX}.GrPaletteSet:(J)V",
        "GrPaletteColorGet":f"{GFX}.GrPaletteColorGet:(J)J",
        "GrPaletteColorSet":f"{GFX}.GrPaletteColorSet:(JJ)V",
        "LBEqu":f"{GFX}.LBEqu:(JJJ)J",
        "WinHorz":f"{GFX}.WinHorz:(JJJ)J", "WinVert":f"{GFX}.WinVert:(JJJ)J",
        "TaskDerivedValsUpdate":f"{GFX}.TaskDerivedValsUpdate:(JJ)V",
        "BreakLock":f"{GFX}.BreakLock:(J)J", "BreakUnlock":f"{TASK}.breakUnlock:(J)J",
        "MemCpy":f"{HOST}.memCpy:(JJJ)J", "StrCpy":f"{HOST}.strCpy:(JJ)J",
        "__GetTicks":f"{IO}.ticksMillis:()J", "Yield":"aiwnios/runtime/GuestScheduler.yieldTask:()V",
        "Sleep":"HcrtGamePrimitives.Sleep:(J)V",
        "Pow":"java/lang/Math.pow:(DD)D", "SndFreq":f"{HOST}.settingsTone:(J)V",
        "JvmUnboundAutoComplete":f"{HOST}.settingsUnboundAutoComplete:()V",
    }
    data = {"ac":f"{HOST}.autoComplete:()J","winmgr":f"{HOST}.winmgr:()J",
            "sys_winmgr_task":f"{HOST}.manager:()J","sys_semas":"aiwnios/runtime/HcrtKernel.semas:()J"}
    opts = [word for flag, table in (("--import",imports),("--data-import",data))
            for name,target in table.items() for word in (flag,f"{name}={target}")]
    methods = "SettingsPush,SettingsPop2,SettingsPop,GrPaletteGet,WinBorder,Refresh,AutoComplete,Ona2Freq,Snd,GameSettingsCheck"
    subprocess.run([sys.executable,ROOT/"tools/holyc-to-jvm.py","--module","--unsafe",
                    *opts,binary,root,src,methods,out/"HcrtGameSettings.class"],timeout=60,check=True,env=env)
