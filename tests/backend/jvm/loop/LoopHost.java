package aiwnios.runtime;

import air.runtime.AirWordClass;
import air.runtime.NativeCalls;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static aiwnios.runtime.HolyCLexHost.method;

/** Compile and load trusted signed-word HolyC modules. */
public final class LoopHost {
    private static DataHeap heap;
    private static long tokens, argcTable, scratchFree, asmName, staticCount;

    public static long fill(long dst,long ch,long n) {
        if(n!=0) heap.allocationTail(dst).asSlice(0,n).fill((byte)ch);
        return dst;
    }
    public static long intermediate_code_table() {return argcTable;}
    public static long prs_stk_free() {return scratchFree;}
    public static long aiwn_asm_sym_name() {return asmName;}
    public static long aiwn_static_cnt() {return staticCount;}
    public static long Lex(long cc) throws Throwable {
        // The original CPrsStk has three unchecked 255-entry stacks.
        // Bound total input tokens before entering any larger live parser depth.
        if(++tokens>512) throw new IllegalArgumentException("HolyC function exceeds runtime token budget");
        return HolyCLexHost.Lex(cc);
    }
    public static void LexExcept(long cc,long message) {
        throw new IllegalArgumentException("HolyC parser rejected source");
    }
    public static long unsupportedFormat(long format,long[] args) {
        throw new UnsupportedOperationException("Plain function: variadic formatting");
    }
    private static long alloc(long n) { return DataHeap.calloc(n,0); }

    public static long cloneAllocation(long address,long task) {
        long size=heap.allocation(address).byteSize();
        long next=DataHeap.malloc(size,task);
        return HolyCLexHost.copy(next,address,size);
    }
    public static void sourceLink(long cc,long h,long offset) {
        // Source records are not published by this bounded compiler host.
    }
    public static void unsupportedBytes(long cc,long offset,long[] args) {
        throw new UnsupportedOperationException("Native static assembly bytes");
    }
    public static void unsupportedWarning(long fmt,long[] args) {
        throw new UnsupportedOperationException("Native warning formatter");
    }
    private static java.lang.invoke.MethodHandle memberFind, hashFind;
    public static long MemberFind(long a,long b) throws Throwable { return (long)memberFind.invokeExact(a,b); }
    public static long HashFind(long a,long b,long c,long d) throws Throwable {
        return (long)hashFind.invokeExact(a,b,c,d);
    }
    public static long length(long a) {
        var str=heap.allocationTail(a);
        for(long i=0;i<str.byteSize();i++) if(str.get(ValueLayout.JAVA_BYTE,i)==0) return i;
        throw new IllegalArgumentException("Unterminated source string");
    }
    public static long compare(long a,long b) {
        var left=heap.allocationTail(a);
        var right=heap.allocationTail(b);
        long limit=Math.min(left.byteSize(),right.byteSize());
        for(long i=0;i<limit;i++) {
            int x=Byte.toUnsignedInt(left.get(ValueLayout.JAVA_BYTE,i));
            int y=Byte.toUnsignedInt(right.get(ValueLayout.JAVA_BYTE,i));
            if(x!=y || x==0) return x-y;
        }
        throw new IllegalArgumentException("Unterminated source string");
    }

    public record Export(String name,int arity) {}

    /** A loaded class and its method signatures; no bootstrap or guest heap is
     * needed to invoke the generated signed-word functions. */
    public static final class CompiledModule {
        private final Class<?> type;
        private final byte[] bytes;
        private final List<Export> exports;

        private CompiledModule(Class<?> type,byte[] bytes,List<Export> exports) {
            this.type=type;
            this.bytes=bytes;
            this.exports=List.copyOf(exports);
        }
        public Class<?> type() { return type; }
        public byte[] classBytes() { return bytes.clone(); }
        public List<Export> exports() { return exports; }

        /** Like the Wasm late-link table, publish opaque call IDs only after
         * this module has been defined and every method was checked/linked. */
        public RegisteredModule registerManaged() throws ReflectiveOperationException {
            var registrations=new LinkedHashMap<String,NativeCalls.Registration>();
            boolean success=false;
            try {
                for(var export:exports) {
                    var handle=method(type,export.name(),long.class,export.arity());
                    registrations.put(export.name(),
                        NativeCalls.registerManaged(handle,"J".repeat(export.arity())+":J"));
                }
                var linked=new RegisteredModule(registrations);
                success=true;
                return linked;
            } finally {
                if(!success) registrations.values().forEach(NativeCalls.Registration::close);
            }
        }

        public long invoke(String name,long... values) throws Throwable {
            Export export=exports.stream().filter(e->e.name().equals(name)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("Function not found: "+name));
            if(values.length!=export.arity())
                throw new IllegalArgumentException(name+" expects "+export.arity()+" arguments");
            MethodHandle handle=method(type,name,long.class,values.length);
            var arguments=new ArrayList<Long>(values.length);
            for(long value:values) arguments.add(value);
            return (long)handle.invokeWithArguments(arguments);
        }
    }

    /** Lifetime of a managed late link. Returned numbers are not addresses. */
    public static final class RegisteredModule implements AutoCloseable {
        private final Map<String,NativeCalls.Registration> registrations;
        private boolean closed;

        private RegisteredModule(Map<String,NativeCalls.Registration> registrations) {
            this.registrations=Map.copyOf(registrations);
        }
        public synchronized long handle(String name) {
            if(closed) throw new IllegalStateException("Managed link is closed");
            var target=registrations.get(name);
            if(target==null) throw new IllegalArgumentException("Function not registered: "+name);
            return target.handle();
        }
        /** As with other managed handles, callers must let outstanding calls return before closing. */
        @Override public synchronized void close() {
            if(closed) return;
            closed=true;
            registrations.values().forEach(NativeCalls.Registration::close);
        }
    }

    private static final AtomicLong NEXT_CLASS=new AtomicLong();

    /** Compile one complete trusted .HC module in the running JVM. */
    public static synchronized CompiledModule compile(byte[] source) throws Throwable {
        if(source.length>4096) throw new IllegalArgumentException("HolyC module exceeds input budget");
        source=source.clone();
        for(byte b:source) if(b==0) throw new IllegalArgumentException("NUL in HolyC source");
        Class<?> lexer=Class.forName("HolyCLex"), expr=Class.forName("HolyCLoop");
        memberFind=method(expr,"MemberFind",long.class,2);
        hashFind=method(expr,"HashFind",long.class,4);
        var bind=method(expr,"LoopBind",void.class,1);
        var parse=method(expr,"LoopFunction",long.class,2);
        var signature=method(expr,"LoopSignature",long.class,2);
        var variable=method(expr,"LoopVariable",long.class,2);
        var inspect=method(expr,"LoopData",long.class,3);
        var opcode=method(expr,"LoopOpcode",long.class,1);
        var size=method(expr,"ExpressionSize",long.class,1);
        var types=method(expr,"ExpressionTypes",void.class,3);
        var valid=method(expr,"FoldArenaOK",long.class,2);
        var count=method(expr,"ExpressionCount",long.class,1);
        var opCode=method(expr,"ExpressionOpcode",long.class,1);
        var node=method(expr,"ExpressionNode",long.class,3);
        long clsSize=(long)size.invokeExact(0L);
        long stride=(long)size.invokeExact(2L), tableSize=(long)size.invokeExact(3L);
        long argcOffset=(long)size.invokeExact(4L);
        byte[] counts;
        try(var stream=expr.getResourceAsStream("/expression-argc.bin")) {
            if(stream==null) throw new IllegalStateException("missing compiler operator metadata");
            counts=stream.readAllBytes();
        }
        if(counts.length!=tableSize) throw new IllegalStateException("compiler operator metadata extent mismatch");
        var functions=new ArrayList<AirWordClass.Function>();
        try(var data=new DataHeap(32L<<20); var scope=data.enter(data.registerHeap());
            var strings=GuestStrings.enter(data); var lexBlobs=strings.registerModule(lexer);
            var exprBlobs=strings.registerModule(expr)) {
            heap=data;
            tokens=0;
            long cc=HolyCLexHost.prepare(lexer,data,source);
            types.invokeExact(alloc(clsSize),alloc(clsSize),alloc(clsSize));
            scratchFree=alloc(8); asmName=alloc(64); staticCount=alloc(8);
            argcTable=alloc(stride*tableSize);
            var table=data.allocation(argcTable);
            for(int i=0;i<counts.length;i++)
                table.set(ValueLayout.JAVA_BYTE,stride*i+argcOffset,counts[i]);
            bind.invokeExact(cc);
            for(long slot=0;;slot++) {
                long name=(long)parse.invokeExact(cc,slot);
                if(name==0) break;
                if(slot>=24) throw new IllegalArgumentException("Too many module functions");
                String symbol=data.allocation(name).getString(0);
                long nodes=(long)count.invokeExact(cc);
                if((long)valid.invokeExact(cc,nodes)==0)
                    throw new AssertionError("CIR list and execution order disagree");
                int nargs=Math.toIntExact((long)signature.invokeExact(cc,0L));
                long nvars=(long)signature.invokeExact(cc,1L);
                if(nvars<nargs || nvars>64) throw new IllegalArgumentException("Bad source locals");
                var locals=new ArrayList<Long>();
                for(long i=0;i<nvars;i++) locals.add((long)variable.invokeExact(cc,i));
                functions.add(CirLoopLowering.lower(symbol,nargs,locals,cc,nodes,opCode,node,opcode,inspect));
            }
        } finally {
            heap=null;
            memberFind=hashFind=null;
            argcTable=scratchFree=asmName=staticCount=0;
            HolyCLexHost.clear();
        }
        byte[] bytes=AirWordClass.emitModule("LiveHolyC"+NEXT_CLASS.getAndIncrement(),functions);
        Class<?> compiled=new ClassLoader() {
            Class<?> loadBytes() { return defineClass(null,bytes,0,bytes.length); }
        }.loadBytes();
        return new CompiledModule(compiled,bytes,
            functions.stream().map(f->new Export(f.name(),f.argc())).toList());
    }

    public static void main(String[] args) throws Throwable {
        boolean server=args.length==1 && args[0].equals("--stdin");
        if(args.length==0) throw new IllegalArgumentException("expected .HC source files or --stdin");
        var requests=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        if(server) {
            System.out.println("jvm-compiler-ready");
            System.out.flush();
        }
        for(int i=0;;i++) {
            String file=server?requests.readLine():i<args.length?args[i]:null;
            if(file==null) break;
            byte[] source;
            try(var in=Files.newInputStream(Path.of(file))) { source=in.readNBytes(4097); }
            CompiledModule module=compile(source);
            for(var export:module.exports()) {
                for(long n:new long[]{-5,0,6,7,8,10,12,100,999}) {
                    long[] actual=new long[export.arity()];
                    for(int j=0;j<actual.length;j++) actual[j]=n+j*2L;
                    System.out.println("loop "+export.name()+" "+n+" "+module.invoke(export.name(),actual));
                }
            }
        }
    }
}
