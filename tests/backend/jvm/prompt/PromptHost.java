package aiwnios.runtime;

import air.runtime.AirWordClass;
import air.runtime.ModuleBlobs;
import air.runtime.TaskContext;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static aiwnios.runtime.HolyCLexHost.method;

/** Single-command entry to the original HolyC ExeCmdLine loop. */
public final class PromptHost {
    private static final long FS=0xf0;
    private static final AtomicLong NEXT=new AtomicLong();
    private static final ThreadLocal<Session> ACTIVE=new ThreadLocal<>();
    private static final ValueLayout.OfLong LONG=ValueLayout.JAVA_LONG_UNALIGNED;

    public record Result(long returned,long answer,long type,boolean newAnswer,double seconds) {}

    private static final class Session {
        final DataHeap heap;
        final Class<?> guest,lexer;
        final ProgramLinker program;
        final ProgramLinker.Publication platform;
        final long bitmap;
        final MethodHandle prompt,stop,node,opcode,control,detail,count,valid,answer;
        long cc,token;
        int reads,compiled;
        ProgramLinker.Publication pending;

        Session(DataHeap heap,Class<?> guest,Class<?> lexer,ProgramLinker program,
                ProgramLinker.Publication platform,long bitmap) throws ReflectiveOperationException {
            this.heap=heap; this.guest=guest; this.lexer=lexer; this.program=program; this.platform=platform; this.bitmap=bitmap;
            prompt=method(guest,"CmdLinePmt",long.class,0);
            stop=method(guest,"PromptStop",void.class,1);
            node=method(guest,"ExpressionNode",long.class,3);
            opcode=method(guest,"ExpressionOpcode",long.class,1);
            control=method(guest,"LoopOpcode",long.class,1);
            detail=method(guest,"LoopData",long.class,3);
            count=method(guest,"ExpressionCount",long.class,1);
            valid=method(guest,"FoldArenaOK",long.class,2);
            answer=method(guest,"PromptAnswer",long.class,1);
        }

        void release() {
            if(pending!=null) pending.close();
            pending=null;
            token=0;
        }
    }

    private static Session current() {
        Session s=ACTIVE.get();
        if(s==null) throw new IllegalStateException("No active HolyC command context");
        return s;
    }

    public static long bitmap() { return current().bitmap; }

    /** The input buffer and semicolon/lookahead convention are the original CmdLinePmt. */
    public static long nextPrompt() throws Throwable {
        Session s=current();
        if(s.reads++==0) return (long)s.prompt.invokeExact();
        s.stop.invokeExact(s.cc);
        return DataHeap.calloc(1,0); // One-shot probe: a bounded EOF, not another prompt.
    }

    public static long getStr(long message,long dft,long flags) {
        return current().platform.invokeImport("input",message);
    }

    /** Optional working-directory decoration is absent in this bounded frontend. */
    public static long noDirectory(long task,long memTask) { return 0; }

    /** The first real prompt prints its original '>' string. */
    public static void print(long format,long[] args) {
        Session s=current();
        if(args.length!=0) throw new UnsupportedOperationException("Prompt result formatter is not bound");
        byte[] text=ModuleBlobs.readCString(s.guest,format);
        if(text==null) throw new IllegalArgumentException("Unregistered prompt format");
        long copy=DataHeap.calloc(text.length,0);
        try {
            MemorySegment.copy(MemorySegment.ofArray(text),0,s.heap.allocation(copy),0,text.length);
            s.platform.invokeImport("output",copy);
        } finally { DataHeap.free(copy); }
    }

    private static byte[] cString(Session s,long address) {
        var tail=s.heap.allocationTail(address);
        if(tail==null) {
            for(Class<?> owner:new Class<?>[]{s.guest,s.lexer}) {
                byte[] blob=ModuleBlobs.readCString(owner,address);
                if(blob!=null) return blob;
            }
            throw new IllegalArgumentException("Unregistered prompt string");
        }
        long n=0;
        while(n<tail.byteSize() && tail.get(ValueLayout.JAVA_BYTE,n)!=0) n++;
        if(n==tail.byteSize()) throw new IllegalArgumentException("Unterminated prompt string");
        return tail.asSlice(0,n+1).toArray(ValueLayout.JAVA_BYTE);
    }

    public static long compare(long a,long b) {
        Session s=current();
        return java.util.Arrays.compareUnsigned(cString(s,a),cString(s,b));
    }

    public static double seconds() { return current().platform.invokeImport("clock")/1_000_000.0; }

    public static long copyString(long dst,long src) {
        Session s=current();
        var source=s.heap.allocationTail(src);
        var target=s.heap.allocationTail(dst);
        if(source==null || target==null) throw new IllegalArgumentException("Unregistered prompt string");
        long size=0;
        while(size<source.byteSize() && source.get(ValueLayout.JAVA_BYTE,size)!=0) size++;
        if(size>=source.byteSize()) throw new IllegalArgumentException("Unterminated prompt string");
        MemorySegment.copy(source,0,target,0,size+1);
        return dst;
    }

    public static void rejectStore(long cc,long b) {
        throw new UnsupportedOperationException("Native AOT not part of the prompt");
    }
    public static void rejectBuffer(long cc,long p,long n) { rejectStore(cc,n); }

    /** Replaces native COCCompile, taking the already-produced live HolyC CIR.
     * No text wrapping, reparsing, native compilation or constant folding here. */
    public static long compileStatement(long cc,long type) throws Throwable {
        Session s=current();
        if(s.cc!=cc || ++s.compiled!=1 || s.pending!=null)
            throw new IllegalArgumentException("Prompt supports exactly one executable statement");
        long count=(long)s.count.invokeExact(cc);
        if((long)s.valid.invokeExact(cc,count)==0)
            throw new IllegalArgumentException("Invalid prompt CIR context");
        long id=NEXT.getAndIncrement();
        String symbol="PromptEntry"+id;
        var body=CirLoopLowering.lower(symbol,0,List.of(),cc,count,s.opcode,s.node,s.control,s.detail);
        byte[] classBytes=AirWordClass.emitModule("LivePromptCommand"+id,List.of(body));
        Class<?> target=new ClassLoader(PromptHost.class.getClassLoader()) {
            Class<?> loadBytes() { return defineClass(null,classBytes,0,classBytes.length); }
        }.loadBytes();
        var entry=method(target,symbol,long.class,0);
        s.pending=s.program.publish(new ProgramLinker.Definition("prompt.command."+id,
            Map.of(symbol,new ProgramLinker.Code(entry,":J")),Map.of()));
        s.token=s.pending.exportToken(symbol);
        long wordType=(long)s.answer.invokeExact(6L);
        s.heap.allocation(type).set(LONG,0,wordType);
        return s.token;
    }

    public static void releaseStatement(long token) {
        Session s=current();
        if(s.token!=token || s.pending==null) throw new IllegalArgumentException("Unregistered prompt command");
        s.release();
    }

    /** Requires a live Fs allocation and entered Java platform I/O scope. */
    public static Result runPrompt(GuestEnvironment environment) throws Throwable {
        synchronized(LoopHost.class) {
            var data=DataHeap.currentOwner();
            Class<?> lexer=Class.forName("HolyCLex"), guest=Class.forName("HolyCLoop");
            long task=TaskContext.load(0,FS);
            long taskBytes=(long)method(guest,"PromptAnswer",long.class,1).invokeExact(0L);
            if(task==0 || data.allocation(task).byteSize()<taskBytes)
                throw new IllegalStateException("Prompt needs a live HolyC task");
            long heap=data.registerHeap();
            var program=environment.linker();
            try(var scope=data.enter(heap); var strings=GuestStrings.enter(data);
                var lexBlobs=strings.registerModule(lexer); var guestBlobs=strings.registerModule(guest);
                var platform=program.publish(new ProgramLinker.Definition("prompt.platform",Map.of(),Map.of(
                    "input",new ProgramLinker.Import("CmdLineGetStr",new ProgramLinker.CallType("J:J"),false),
                    "output",new ProgramLinker.Import("PutS",new ProgramLinker.CallType("J:J"),false),
                    "clock",new ProgramLinker.Import("__GetTicksHP",new ProgramLinker.CallType(":J"),false))))) {
                long bitmap=DataHeap.calloc(64,0);
                try(var in=guest.getResourceAsStream("/prompt-bitmap.bin")) {
                    if(in==null) throw new IllegalStateException("Missing original prompt whitespace bitmap");
                    byte[] bits=in.readAllBytes();
                    if(bits.length!=64) throw new IllegalStateException("Invalid prompt whitespace bitmap");
                    MemorySegment.copy(MemorySegment.ofArray(bits),0,data.allocation(bitmap),0,bits.length);
                }
                var session=new Session(data,guest,lexer,program,platform,bitmap);
                if(ACTIVE.get()!=null) throw new IllegalStateException("Prompt context is already active");
                ACTIVE.set(session);
                try {
                    session.cc=LoopHost.initialize(lexer,guest,data,new byte[0]);
                    method(guest,"PromptStart",void.class,1).invokeExact(session.cc);
                    method(guest,"LoopBind",void.class,1).invokeExact(session.cc);
                    long result=(long)method(guest,"ExeCmdLine",long.class,1).invokeExact(session.cc);
                    if(session.compiled!=1 || session.pending!=null || session.reads<2)
                        throw new IllegalStateException("Expected one compiled and retired prompt command");
                    return new Result(result,(long)session.answer.invokeExact(1L),
                        (long)session.answer.invokeExact(2L),(long)session.answer.invokeExact(4L)!=0,
                        Double.longBitsToDouble((long)session.answer.invokeExact(3L)));
                } finally {
                    session.release();
                    ACTIVE.remove();
                    LoopHost.clearCompiler();
                }
            } finally { data.retireHeap(heap); }
        }
    }
}
