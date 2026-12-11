#!/usr/bin/env python3
"""Compare authentic JVM prompt-submitted statements to native ExePutS2."""
import argparse
import importlib.util
import os
from pathlib import Path
import select
import subprocess
import tempfile

HERE=Path(__file__).resolve().parent


def run(binary,boot,jdk,air,out):
    spec=importlib.util.spec_from_file_location('module_probe',HERE.parent/'loop/probe.py')
    module=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    module.AIR_ROOT=air
    module.build(out,binary,boot,jdk,prompt=True)
    native=out/'native-reference'
    native.mkdir()
    for name in ('Src','Doc','God','HCRT2.BIN','HCRT2.DBG.Z'):
        (native/name).symlink_to(boot/name)
    source=['21*2+9;', '(-225)/14;', '1<<33 | 2;', '(-9)>>2;', '0x1234^255;',
            '37 > 9;', "('AB')+1;", '11 /* nested /* comment */ here */ * 2;',
            '(7+8)*2-3;', '!1;', '(-19)%4;']
    (native/'Prompt.HC').write_text(''.join(f'"prompt %d\\n",ExePutS2("{s}");\n' for s in source)
                                   +'ExitAiwnios(0);\n')
    env={k:v for k,v in os.environ.items() if not k.startswith('AIWN_')}
    env.update(SDL_VIDEODRIVER='dummy',SDL_AUDIODRIVER='dummy',AIWN_BLOCK_BACKEND='1',AIWN_BLOCK_STRICT='1')
    result=subprocess.run([binary,'-F','-dc','Prompt.HC'],cwd=native,env=env,stdin=subprocess.DEVNULL,
                          capture_output=True,check=True,timeout=30)
    expected=[l for l in result.stdout.splitlines() if l.startswith(b'prompt ')]
    if len(expected)!=len(source):
        raise ValueError(f'Native HolyC prompt reference did not run: {result.stdout[-3000:]!r}')
    isolate=out/'runtime-only'
    isolate.mkdir()
    argv=[jdk/'bin/java','-Xverify:all','--illegal-native-access=deny','-cp',out,
          'aiwnios.runtime.PromptOracle']
    options=dict(cwd=isolate,env={'PATH':'','LC_ALL':'C'},
                 stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
    for command,oracle in zip(source,expected,strict=True):
        with subprocess.Popen(argv,**options) as jvm:
            try:
                # The actual guest CmdLinePmt prints and flushes '>' before
                # any statement exists in the live JVM input.
                if not select.select([jvm.stdout],[],[],10)[0] or jvm.stdout.read(1)!=b'>':
                    raise ValueError('The real JVM CmdLinePmt did not display its prompt')
                got,error=jvm.communicate((command+'\n').encode(),timeout=10)
            except BaseException:
                jvm.kill()
                raise
            if jvm.returncode or got.strip()!=oracle:
                raise ValueError(f'{command!r}: {got!r} vs {oracle!r}, err {error[-1500:]!r}')
    for bad in (b'',b'21*2+9; 6+1;\n',b'0.25;\n'):
        result=subprocess.run(argv,cwd=isolate,env={'PATH':'','LC_ALL':'C'},
                              input=bad,capture_output=True,timeout=10)
        if result.returncode==0 or b'\nprompt ' in result.stdout:
            raise ValueError(f'Expected the bounded prompt to reject {bad!r}')
    print(f'{len(expected)} live JVM prompt submissions matched native ExePutS2 and updated Fs answer state.')


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('aiwnios',type=Path)
    p.add_argument('boot',type=Path)
    p.add_argument('--jdk',type=Path,required=True)
    p.add_argument('--air-runtime',type=Path,default=HERE.parents[3]/'vendor/air')
    p.add_argument('--output',type=Path,help='new output directory')
    a=p.parse_args()
    with tempfile.TemporaryDirectory() as temp:
        out=a.output.resolve() if a.output else Path(temp)
        if a.output: out.mkdir()
        run(a.aiwnios.resolve(strict=True),a.boot.resolve(strict=True),a.jdk.resolve(strict=True),
            a.air_runtime.resolve(strict=True),out)
