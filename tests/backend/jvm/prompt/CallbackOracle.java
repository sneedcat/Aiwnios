package aiwnios.runtime;

import air.runtime.TaskContext;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import static aiwnios.runtime.HolyCLexHost.method;

/** Run several real guest sessions in one VM, so a stale or foreign token
 * cannot be mistaken for an arbitrary number from a different JVM. */
public final class CallbackOracle {
    private static long run(String script,int errors) throws Throwable {
        Class<?> guest=Class.forName("HolyCLoop");
        var answer=method(guest,"PromptAnswer",long.class,1);
        var input=new ByteArrayInputStream(script.getBytes(StandardCharsets.US_ASCII));
        var output=new ByteArrayOutputStream();
        try(var data=new DataHeap(64L<<20); var scope=data.enter(data.registerHeap());
            var env=new GuestEnvironment(data,input,output,16)) {
            long task=DataHeap.calloc((long)answer.invokeExact(0L),0);
            env.io().mount('T',Path.of(".").toRealPath(),false);
            try(var tls=TaskContext.enter(0xf0,task,0xf8,1);
                var io=env.enter(env.io().newTask(data,'T'))) {
                method(guest,"PromptTestQueue",void.class,0).invokeExact();
                var result=PromptHost.runSession(env);
                if(result.errors()!=errors || result.last()==null ||
                   output.toString(StandardCharsets.US_ASCII).lines()
                         .filter(line->line.contains("Compiler: Guest callback:")).count()!=errors)
                    throw new AssertionError("Unexpected callback diagnostics: "+output);
                return result.last().answer();
            }
        }
    }

    public static void main(String[] args) throws Throwable {
        // Native AIR x64 currently passes the bits of x as z on this
        // indirect call. Check the JVM result against the expression,
        // not against that native bug (the integer cases compare both).
        long mixed=run("F64 MixedCB(F64 x,I64 z){return x*z;}\nCBMix(&MixedCB,1.25);\n",0);
        if(mixed!=Double.doubleToRawLongBits(1.25*2+2.5)) throw new AssertionError("F64 callback: "+mixed);
        String definition="I64 PlusOne(I64 i){return i+1;}\n";
        long stale=run(definition+"&PlusOne;\n",0);
        if(stale==0) throw new AssertionError("Missing expired token");
        try(var other=new ProgramLinker()) {
            var code=new ProgramLinker.Code(MethodHandles.identity(long.class),"J:J");
            var publication=other.publish(new ProgramLinker.Definition("other",Map.of("echo",code),Map.of()));
            long foreign=publication.exportToken("echo");
            if(foreign==stale || other.invoke(foreign,new ProgramLinker.CallType("J:J"),42)!=42)
                throw new AssertionError("Expected an independently live foreign code token");
            long result=run(definition+"CBAsk("+stale+",1);\nCBAsk("+foreign+",1);\n"+
                "CBAsk(0,1);\nCBAsk(120,1);\n"+
                "U64 WrongResult(I64 i){return i;}\nCBAsk(&WrongResult,1);\n"+
                "I64 WrongArg(U64 i){return i;}\nCBAsk(&WrongArg,1);\n"+
                "I64 WrongDepth(I64 *p){return 9;}\nCBAsk(&WrongDepth,1);\n"+
                "I64 WrongCount(I64 i,I64 j){return j;}\nCBAsk(&WrongCount,1);\n"+
                "CBAlias(&PlusOne,&WrongArg,1);\n"+
                "CBAsk(&PlusOne,37);\n",9);
            if(result!=42) throw new AssertionError("Guest did not recover after invalid callbacks: "+result);
        }
        System.out.println("Image callback: stale, foreign, null, bogus and wrong ABIs (even on an unselected branch) rejected, prompt recovered.");
    }
}
