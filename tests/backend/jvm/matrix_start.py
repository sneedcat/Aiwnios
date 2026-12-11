"""Build the original HolyC fixed-point matrix kernels as checked JVM modules."""

import subprocess
import sys
from taskinit_full import ROOT, body

HOST = "aiwnios/runtime/HcrtMatrix"


def prepare(binary, root, out, env):
    def emit(owner, source, methods, imports, *extra):
        code = out / (owner + ".HC")
        code.write_bytes(b"#define GR_SCALE (1<<32)\n" + b"\n".join(source))
        opts = [word for name, binding in imports.items()
                for word in ("--import", f"{name}={binding}")]
        subprocess.run([sys.executable, ROOT / "tools/holyc-to-jvm.py", "--unsafe",
                        "--module", *extra, *opts, binary, root, code, methods,
                        out / (owner + ".class")], check=True, timeout=60, env=env)

    # Matrix temporaries live on the emitting thread's AIR private frame.
    # All public pointer entry points go through the checked HcrtMatrix methods.
    memory = {"MemSet": f"{HOST}.set:(JJJ)J@1",
              "MAlloc": f"{HOST}.allocate:(JJ)J"}
    graphics = (ROOT / "Src/GrGlbls.HC").read_bytes().replace(b"} gr;", b"};\nextern CGrGlbls gr;")
    emit("HcrtMatrixProduct", (
            graphics,
            body("GrDC.HC", b"public U0 Mat4x4MulXYZ(", b"public U0 DCTransform("),
            body("GrDC.HC", b"public I64 *Mat4x4IdentEqu(", b"#help_index"),
            body("GrMath.HC", b"public I64 *Mat4x4MulMat4x4Equ(", b"public I64 *Mat4x4Equ("),
            b"I64 MatrixDCBytes(){return sizeof(CDC);}",
         ), "Mat4x4MulXYZ,Mat4x4IdentEqu,Mat4x4IdentNew,Mat4x4NormSqr65536,DCMat4x4Set,"
            "Mat4x4MulMat4x4Equ,Mat4x4MulMat4x4New,MatrixDCBytes", {
             **memory, "SqrI64": "HcrtCompiledGraphics.SqrI64:(J)J",
         }, "--data-import", "gr=aiwnios/runtime/HcrtGraphics.graphics:()J")

    emit("HcrtMatrixRotation", (
            body("GrMath.HC", b"public I64 *Mat4x4Equ(", b"public U0 DCThickScale("),
            body("GrMath.HC", b"public I64 *Mat4x4TranslationEqu(", b"public Bool DCSymmetrySet("),
         ), "Mat4x4Equ,Mat4x4New,Mat4x4RotX,Mat4x4RotY,Mat4x4RotZ,Mat4x4Scale,"
            "Mat4x4TranslationEqu,Mat4x4TranslationAdd", {
             **memory, "MemCpy": f"{HOST}.copy:(JJJ)J@3",
             "Mat4x4MulMat4x4Equ": f"{HOST}.product:(JJJ)J@7",
             "Cos": "java/lang/Math.cos:(D)D",
             "Sin": "java/lang/Math.sin:(D)D",
         })

    # Only pointer-free original bodies in this module. The loader derives the
    # HolyC type (including width, result and defaults) from the boot manifest.
    emit("HcrtGameMath", (
            body("KMathB.HC", b"F64 Clamp(", b"//See $LK,"),
            body("KMathB.HC", b"I64 AbsI64("),
            body("KMath.HC", b"I64 ClampI64(", b"#ifdef BOOTSTRAP"),
            body("KMath.HC", b"I64 DistSqrI64(", b"public U0 R2P("),
            body("KMath.HC", b"F64 Trunc(", b"//on aarch64"),
            body("KMath.HC", b"F64 Sqr(F64 a)", b"#endif"),
         ), "Clamp,ClampU64,Min,Max,FloorU64,CeilU64,RoundI64,FloorI64,CeilI64,"
            "AbsI64,ClampI64,DistSqrI64,Trunc,SignI64,Sign,Sqr", {})

    emit("HcrtVectorMath", (
            body("KMath.HC", b"F64 D3Norm("),
            body("GrMath.HC", b"public F64 D3I32Dist(", b"#help_index"),
         ), "D3Norm,D3NormSqr,D3Zero,D3MulEqu,D3Sub,D3Equ,D3Mul,D3SubEqu,D3Div,D3DivEqu,"
            "D3Dist,D3DistSqr,D3Add,D3AddEqu,D3Copy,D3Cross,D3Dot,D3Unit,"
            "D3I32Dist,D3I32DistSqr,D3I32Norm,D3I32NormSqr",
         {"SqrI64": "HcrtCompiledGraphics.SqrI64:(J)J"})
