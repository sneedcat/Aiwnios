package aiwnios.runtime;

import java.lang.invoke.MethodHandle;
import java.util.HashMap;
import java.util.Set;

import static aiwnios.runtime.LiveDataMemory.Checked;

/** Real captured AOT methods. The ordinary prompt covers the fixed/default
 * ABI, here we also exercise bounds and exception recovery directly. */
public final class VariadicOracle {
    private static void fault(MethodHandle fn,long first,long... words) throws Throwable {
        try {
            fn.invokeWithArguments(first,words);
        } catch(PromptHost.SourceFailure expected) {
            if(expected.getMessage().startsWith("Guest varargs:")) return;
            throw expected;
        }
        throw new AssertionError("Invalid varargs access succeeded");
    }

    private static void directFault(MethodHandle fn,long first) throws Throwable {
        try {
            long answer=(long)fn.invokeExact(first);
            throw new AssertionError("Invalid nested access succeeded: "+answer);
        } catch(PromptHost.SourceFailure expected) {
            // A mismatched unwind must not mask the real guest failure.
            if(!expected.getMessage().equals("Guest varargs: Access outside checked HCRT operands")) throw expected;
        }
    }

    private static void released(long address) {
        try {
            Checked.load64(address);
            throw new AssertionError("Expired argv was still accessible");
        } catch(IndexOutOfBoundsException expected) {}
    }

    public static void main(String[] args) throws Throwable {
        var methods=new HashMap<String, MethodHandle>();
        for(var target:KernelExports.automatic(VariadicOracle.class.getClassLoader(),Set.of()))
            methods.put(target.signature().name(),target.handle());
        var word=methods.get("VAWord");
        var read=methods.get("VARead");
        var set=methods.get("VASet");
        var count=methods.get("VACount");
        if(methods.containsKey("VAEscape")) throw new AssertionError("Published temporary argv");
        try(var heap=DataHeap.shared(4L<<20); var task=heap.enter(heap.registerHeap())) {
            long dst=DataHeap.calloc(8,0);
            try(var outer=new Checked.Scope(new long[]{8},new Object[]{dst})) {
                if((long)set.invokeExact(dst,new long[]{-10,61})!=0L || Checked.load64(dst)!=51L)
                    throw new AssertionError("Lost typed pointer or void result");
                // An integer word is not a guest pointer grant. Neither the
                // live allocation nor authorization in the caller is enough.
                fault(read,0L,dst);
                fault(word,0L);
                fault(word,-1L,11L);
                fault(word,0L,new long[16]);
                if((long)count.invokeExact(new long[16])!=16L)
                    throw new AssertionError("Lost maximum guest arity");
                long older=Checked.beginArgv(1);
                Checked.store64(older,51);
                long newer=Checked.beginArgv(0);
                if(newer==0) throw new AssertionError("Null empty argv");
                released(newer);
                try {
                    Checked.endArgv(older);
                    throw new AssertionError("Out-of-order argv release");
                } catch(IllegalStateException expected) {}
                Checked.endArgv(newer);
                if(Checked.load64(older)!=51L) throw new AssertionError("Lost outer argv");
                Checked.endArgv(older);
                released(older);
                directFault(methods.get("VADirectRead"),dst);
                directFault(methods.get("VANoTail"),0L);
                directFault(methods.get("VABadIndex"),-1L);
                var deep=methods.get("VADeepIndex");
                for(int i=0;i<1024;i++) {
                    fault(word,1L,11L);
                    directFault(deep,1L);
                }
                if((long)deep.invokeExact(0L)!=51L)
                    throw new AssertionError("Nested call did not recover");
                if((long)word.invokeExact(1L,new long[]{1L,51L})!=51L || Checked.load64(dst)!=51L)
                    throw new AssertionError("Failed to restore caller or failed to rewind argv");
            }
            DataHeap.free(dst);
        }
        System.out.println("Checked varargs: pointer, void, bounds, no grants and 1024 + 1024 nested guest faults passed.");
    }
}
