"""Generate checked scalar HCRT entry points from the pinned native symbol table.

No name allowlist of HolyC functions, raw code/address bridge, or generated
fallback. Routines may call other accepted source bodies or pure Java math.
Record compiler/dependency failures per symbol and leave those names unbound.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path
import re
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[4]
# The only non-HolyC dependencies are fixed pure host Math services.
HOST_MATH = {
    "Sin": "java/lang/Math.sin:(D)D",
    "Cos": "java/lang/Math.cos:(D)D",
    "Tan": "java/lang/Math.tan:(D)D",
    "ASin": "java/lang/Math.asin:(D)D",
    "ACos": "java/lang/Math.acos:(D)D",
    "ATan": "java/lang/Math.atan:(D)D",
    "Exp": "java/lang/Math.exp:(D)D",
    "Ln": "java/lang/Math.log:(D)D",
    "Log10": "java/lang/Math.log10:(D)D",
    "Ceil": "java/lang/Math.ceil:(D)D",
    "Floor": "java/lang/Math.floor:(D)D",
    "Sqrt": "java/lang/Math.sqrt:(D)D",
}

TOKEN = re.compile(rb"\b[A-Za-z_]\w*\b")
# Preserve byte offsets and newlines while masking prose, strings, chars,
# original DolDoc links and disabled text embedded in source comments.
PROSE = re.compile(rb"//[^\n]*|/\*[\s\S]*?\*/|\"(?:\\[\s\S]|[^\"\\])*\"|'(?:\\[\s\S]|[^'\\])*'|\$[^$\n]*\$")
HEADER = re.compile(
    rb"^[\t ]*(?:(?:public|private|extern|import|inline|_extern)\s+)*"
    rb"[A-Za-z_]\w*[\t ]+\**(?P<name>[A-Za-z_]\w*)[\t ]*(?P<open>\()", re.M
)


def mask(source):
    return PROSE.sub(lambda m: re.sub(rb"[^\n]", b" ",m[0]), source)


def matching(code, start, opening, closing):
    depth=0
    for i in range(start,len(code)):
        if code[i]==opening: depth+=1
        elif code[i]==closing:
            depth-=1
            if depth==0: return i
    raise ValueError("unbalanced native source body")


@dataclass(frozen=True)
class Symbol:
    name: str
    qualifiers: int
    attrs: int
    code: bool
    result: str
    args: tuple

    def reject(self):
        if not self.code or self.qualifiers&0x40800000:
            return "not-exportable-native"
        if self.attrs&0x7f00 or len(self.args)>16:
            return "native-intrinsic-or-variadic-abi"
        if any(int(t.split(":")[1]) or int(t.split(":")[2]) not in {1,2,3,4,5,6,7,8,10}
               for t in (self.result,*self.args)):
            return "requires-checked-pointer-or-effectful-abi"
        if any(int(t.split(":")[3])&30 for t in self.args):
            return "requires-specialized-parameter-abi"
        return ""


def inventory(path):
    version,*rows=path.read_text("ascii").splitlines()
    if version!="AIWNIOS-HCRT-FUNCTIONS-2":
        raise ValueError("Unsupported native ABI manifest")
    out={}
    for row in rows:
        name,flags,attrs,arity,code,result,*args=row.split("\t")
        if name in out or int(arity)!=len(args):
            raise ValueError("Invalid native ABI manifest")
        out[name]=Symbol(name,int(flags),int(attrs),code=="1",result,tuple(args))
    return out


class NativeSources:
    def __init__(self, path, root):
        self.root=root.resolve(strict=True)
        self.links={}
        self.files={}
        for native in path.read_text("ascii").splitlines():
            name,basename,line=native.split("\t")
            if not re.fullmatch(r"[A-Za-z_]\w*\.(?:HC|HH)",basename):
                raise ValueError("Native source lies outside pinned kernel source tree")
            if name in self.links or int(line)<1:
                raise ValueError("Invalid or duplicate native source link")
            self.links[name]=(basename,int(line))

    def region(self,name):
        basename,lineno=self.links[name]
        if basename not in self.files:
            path=(self.root/basename).resolve(strict=True)
            if path.parent != self.root:
                raise ValueError("Native source lies outside pinned kernel source tree")
            source=path.read_bytes().split(b"\0",1)[0]
            text=mask(source)
            headers={}
            for hit in HEADER.finditer(text):
                headers.setdefault(hit["name"].decode("ascii"),[]).append(hit)
            self.files[basename]=(source,text,headers)
        source,text,headers=self.files[basename]
        hits=headers.get(name,())
        found=[]
        for hit in hits:
            header_line=text.count(b"\n",0,hit.start())+1
            if abs(lineno-header_line)>6: continue
            end=matching(text,hit.start("open"),40,41)+1
            opening=end+(len(text[end:])-len(text[end:].lstrip()))
            if text[opening:opening+1]!=b"{": continue
            close=matching(text,opening,123,125)+1
            found.append((abs(header_line-lineno),hit.start(),opening,close))
        if not found: raise ValueError("native definition has no original source body")
        found.sort()
        if len(found)>1 and found[0][0]==found[1][0]:
            raise ValueError("ambiguous native definition")
        _,start,opening,close=found[0]
        return source[start:close],text[opening:close]


def compile_inventory(binary,boot,out,workers):
    symbols=inventory(out/"hcrt-functions.tsv")
    sources=NativeSources(out/"hcrt-sources.tsv",boot/"Src")
    bodies, errors = {}, {}
    for name,symbol in symbols.items():
        bad=symbol.reject()
        if bad:
            errors[name]=bad
            continue
        try: bodies[name]=sources.region(name)
        except (KeyError, FileNotFoundError): errors[name]="no-native-source-link"
        except ValueError as ex: errors[name]=str(ex)
    # Fixed import names are services, not native executable addresses.
    # A name encountered in a source body must itself be an allowed scalar
    # source or one of those explicit services.
    deps={}
    for name,(_,text) in bodies.items():
        mentioned={n.decode("ascii") for n in TOKEN.findall(text)}
        deps[name]=sorted((mentioned&symbols.keys())-{name})

    def run(name):
        direct=[]
        selected=set()
        imports={}
        def close(n):
            if n in selected: return
            if n in HOST_MATH and n!=name:
                imports[n]=HOST_MATH[n]
                return
            if n not in bodies:
                raise ValueError("dependency "+n+": "+errors.get(n,"no selectable body"))
            selected.add(n)
            for dependency in deps[n]: close(dependency)
            direct.append(n)
        if name not in bodies:
            return name,"-","not-emitted",errors[name]
        try:
            close(name)
        except ValueError as ex:
            return name,"-","blocked-dependency",str(ex)
        if len(direct)>128:
            return name,"-","blocked-dependency","module exceeds existing JVM export limit"
        owner="HcrtAuto_"+name
        # The original routines may mutually recurse. Typed native externs
        # in KernelA.HH are still available at compile time. Helper methods
        # present in the class are not automatically published as exports.
        with tempfile.TemporaryDirectory(prefix="auto-hcrt-",dir=out) as directory:
            source=Path(directory)/"Closure.HC"
            source.write_bytes(b"\n\n".join(bodies[label][0] for label in direct)+b"\n")
            imp=[x for key,binding in sorted(imports.items()) for x in ("--import",f"{key}={binding}")]
            try:
                result=subprocess.run([sys.executable,ROOT/"tools/holyc-to-jvm.py","--module","--frame-only",*imp,
                                   binary,boot,source,",".join(direct),out/(owner+".class")],
                                  capture_output=True,text=True,errors="replace",timeout=60)
            except subprocess.TimeoutExpired:
                return name,"-","compiler-rejected","compiler timed out"
            if result.returncode:
                lines=result.stderr.splitlines()
                diagnostic=next((x for x in lines if x.startswith("air-jvm: ")),None)
                if diagnostic:
                    return name,"-","compiler-rejected",re.sub(r"[^ -~]","?",diagnostic[:220])
                # Other output can include absolute working-tree names.
                # Preserve the compiler category without exporting paths.
                return name,"-","compiler-rejected","native source or dependency was rejected"
        return name,owner,"emitted",",".join(direct)

    with ThreadPoolExecutor(max_workers=workers) as pool:
        report=list(pool.map(run,sorted(symbols)))
    (out/"hcrt-auto.tsv").write_text("AIWNIOS-HCRT-AUTO-1\n" +
        "".join("\t".join(row)+"\n" for row in report),encoding="ascii")
    print(f"Automatic HCRT: {sum(row[2]=='emitted' for row in report)}/{len(symbols)} emitted as checked JVM modules",
          flush=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary",type=Path)
    parser.add_argument("boot",type=Path)
    parser.add_argument("output",type=Path)
    parser.add_argument("--workers",type=int,default=6)
    args=parser.parse_args()
    if not 1<=args.workers<=32: parser.error("workers must be between 1 and 32")
    compile_inventory(args.binary.resolve(),args.boot.resolve(),args.output.resolve(),args.workers)


if __name__=="__main__":
    main()
