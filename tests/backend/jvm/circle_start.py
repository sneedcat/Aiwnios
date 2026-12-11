"""Export the original HolyC circle raster primitive and its managed plot callback."""
from pathlib import Path
import subprocess
import sys
from taskinit_full import ROOT, body

HOST = "aiwnios/runtime/HcrtGraphics"


def prepare(binary, root, out, env):
    source = out/"Circle.HC"
    globals_ = (ROOT/"Src/GrGlbls.HC").read_bytes().replace(b"} gr;",b"};\nextern CGrGlbls gr;")
    source.write_bytes(b"\n".join((
        globals_, b"extern CTask *sys_winmgr_task;",
        body("GrMath.HC",b"public Bool Circle(",b"public Bool Ellipse("),
        body("GrPrimatives.HC",b"Bool GrPlot1(",b"public I64 GrPeek("),
        body("GrPrimatives.HC",b"Bool GrLinePlot(",b"public Bool GrLine("),
        body("GrPrimatives.HC",b"public Bool GrCircle(",b"public Bool GrEllipse("),
        Path(__file__).with_name("CircleRaster.HC").read_bytes(),
        b"I64 CirclePixels(CDC *dc) {return dc->body;}",
    )))
    methods = "Circle,GrPlot1,GrLinePlot,GrCircle,CircleRaster,CirclePixels"
    imports = {
        "GrBlot":f"{HOST}.unsupportedBrush:(JJJJ)J",
        "GrBlot3":f"{HOST}.unsupportedBrush3:(JJJJJ)J",
        "GrPlot0":"HcrtCompiledGraphics.GrPlot0:(JJJ)J",
        "IsPixCovered0":"HcrtCompiledGraphics.IsPixCovered0:(JJJ)J",
        "Ceil":"java/lang/Math.ceil:(D)D",
        "Cos":"java/lang/Math.cos:(D)D",
        "Sin":"java/lang/Math.sin:(D)D",
    }
    opts = [word for name,target in imports.items() for word in ("--import",f"{name}={target}")]
    subprocess.run([sys.executable,ROOT/"tools/holyc-to-jvm.py","--module","--unsafe",
                    "--managed-indirect","Circle","--code-address",f"GrLinePlot={HOST}.circlePlotHandle:()J",
                    "--data-import",f"gr={HOST}.graphics:()J","--data-import",f"sys_winmgr_task={HOST}.manager:()J",
                    *opts,binary,root,source,methods,out/"HcrtGamePrimitives.class"],
                    timeout=60,check=True,env=env)
