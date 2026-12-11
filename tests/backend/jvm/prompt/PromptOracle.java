package aiwnios.runtime;

import air.runtime.TaskContext;
import java.nio.file.Path;

import static aiwnios.runtime.HolyCLexHost.method;

public final class PromptOracle {
    public static void main(String[] args) throws Throwable {
        Class<?> guest=Class.forName("HolyCLoop");
        var answer=method(guest,"PromptAnswer",long.class,1);
        long taskBytes=(long)answer.invokeExact(0L), answerType=(long)answer.invokeExact(5L);
        try(var data=new DataHeap(32L<<20); var scope=data.enter(data.registerHeap());
            var env=new GuestEnvironment(data,System.in,System.out,16)) {
            long task=DataHeap.calloc(taskBytes,0);
            env.io().mount('T',Path.of(".").toRealPath(),false);
            try(var tls=TaskContext.enter(0xf0,task,0xf8,1);
                var io=env.enter(env.io().newTask(data,'T'))) {
                var out=PromptHost.runPrompt(env);
                if(out.returned()!=out.answer() || out.type()!=answerType || !out.newAnswer() ||
                   !Double.isFinite(out.seconds()) || out.seconds()<0)
                    throw new AssertionError("Original HolyC prompt did not publish its task answer: "+out);
                if(TaskContext.load(0,0xf0)!=task || DataHeap.currentOwner()!=data)
                    throw new AssertionError("Prompt did not restore its runtime scopes");
                System.out.printf("\nprompt %d%n",out.answer());
            }
        }
    }
}
