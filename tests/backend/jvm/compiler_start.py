"""Export the unchanged compiler startup bodies and prepare their native oracle."""
import re
import subprocess
import sys
from pathlib import Path
from taskinit_full import ROOT, body

HOST = "aiwnios/runtime/HcrtCompilerStartup"


def prepare(binary, root, out, env):
    code = body("CInit.HC", b"U0 CmpLoadDefines(", b"//From AsmInit.HC ?")
    names = list(dict.fromkeys(re.findall(rb'DefineLstLoad\("(\w+)"', code)))
    checks = Path(__file__).with_name("CompilerChecks.HC").read_bytes()
    checks += b'U8 *DefName(I64 i) { switch(i) {\n' + b"".join(
        b'case %d: return "%s";\n' % (i,n) for i,n in enumerate(names)) + b'default: return NULL; } }\n'
    checks += b'I64 DefTotal() {return %d;}\n' % len(names)
    source = out/"HcrtCompiledDefines.HC"
    source.write_bytes(b"\n".join([
        b"extern CCmpGlbls cmp;",
        body("KHashA.HC", b"I64 HashStr(", b"CHash *HashFind("),
        body("KHashA.HC", b"U0 HashAdd(", b"extern U0 HashDel("),
        body("KDefine.HC", b"CHashDefineStr *DefineLstLoad(", b"U0 UndefinedDefine("), code, checks]))
    methods = ("CmpLoadDefines,DefineLstLoad,HashStr,HashMix,HashIdx,HashAdd,CmpFillTables,"
               "DefEntry,DefDigest,DefName,DefTotal,DefLink,CmpBytes,CmpDigest")
    imports = {"Caller":f"{HOST}.caller:(J)J", "MStrPrint":f"{HOST}.format:(J[J)J",
               "MemCpy":f"{HOST}.memcpy:(JJJ)J", "MAlloc":"aiwnios/runtime/DataHeap.malloc:(JJ)J",
               "CAlloc":"aiwnios/runtime/DataHeap.calloc:(JJ)J", "StrNew":"aiwnios/runtime/GuestStrings.strNew:(JJ)J"}
    opts = [arg for n,v in imports.items() for arg in ("--import", f"{n}={v}")]
    subprocess.run([sys.executable, ROOT/"tools/holyc-to-jvm.py", "--unsafe", "--module", *opts,
                    "--data-import", f"cmp={HOST}.cmp:()J", binary, root, source, methods,
                    out/"HcrtCompiledDefines.class"], check=True, timeout=60, env=env)
    (root/"CompilerOracle.HC").write_bytes(body("KHashA.HC", b"I64 HashStr(", b"CHash *HashFind(") + checks+b'''
I64 i;
CmpLoadDefines;
CmpFillTables;
for(i=0;i<DefTotal;i++) "boot-def %s %016X\\n",DefName(i),DefDigest(DefName(i));
"boot-cmp %016X\\n",CmpDigest;
ExitAiwnios(0);
''')
    run = subprocess.run([binary, "-F", "-dc", "CompilerOracle.HC"], cwd=root, env=env,
                         capture_output=True, check=True, text=True, timeout=60)
    records = re.findall(r"^boot-(?:def|cmp) [^\r\n]+$", run.stdout, re.M)
    if len(records) != len(names)+1 or any(row.endswith(" 0000000000000000") for row in records): raise ValueError(f"Native compiler-state oracle failed: {run.stdout[-1000:]}")
    return records
