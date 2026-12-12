package aiwnios.runtime;

import air.runtime.AirWordClass;
import air.runtime.ModuleBlobs;
import air.runtime.TaskContext;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static aiwnios.runtime.HolyCLexHost.method;

/** Terminal entry to the original HolyC ExeCmdLine loop. */
public final class PromptHost {
    private static final long FS=0xf0;
    private static final long COMPILER=0x72656c69706d6f43L; // HolyC 'Compiler', low byte first
    private static final AtomicLong NEXT=new AtomicLong();
    private static final ThreadLocal<Session> ACTIVE=new ThreadLocal<>();
    private static final ValueLayout.OfLong LONG=ValueLayout.JAVA_LONG_UNALIGNED;
    private static final ProgramLinker.CallType TASK_ENTRY=new ProgramLinker.CallType("J:J");

    public record Result(long returned,long answer,long type,boolean newAnswer,double seconds) {}

    public record SessionResult(int commands,int errors,Result last,int definitions) {}

    private record Parameter(long raw,String name,long depth) {}
    private record Field(String name,Parameter type,long offset,long size,long count) {}
    private record RecordType(String name,long size,List<Field> fields) {}
    private record Definition(AirWordClass.Function prototype,MethodHandle handle,Parameter returnType,
                              List<Parameter> parameters,Map<Integer,Long> defaults,long token) {}
    private record Global(String name,long address,Parameter parameter,List<Long> shape,long extent,long width,
                          AirWordClass.Type type,
                          Map<String,RecordType> records) {}

    /** Only explicit source diagnostics take the guest compiler recovery path. */
    private static final class SourceFailure extends IllegalArgumentException {
        SourceFailure(String message) { super(message); }
    }

    private static final class Session {
        final DataHeap heap;
        final GuestTerminal terminal;
        final GuestEnvironment.Registry registry;
        final Class<?> guest,lexer;
        final ProgramLinker program;
        final ProgramLinker.Publication platform;
        final long bitmap,durableHeap;
        final MethodHandle prompt,stop,node,opcode,control,detail,count,valid,answer,
            typeInfo,typeResolve,recordNew,recordMember;
        final Map<String,MethodHandle> variadicTargets=new LinkedHashMap<>();
        final LinkedHashMap<String,Definition> platformFunctions=new LinkedHashMap<>();
        final LinkedHashMap<String,Definition> definitions=new LinkedHashMap<>();
        final ArrayList<ProgramLinker.Publication> code=new ArrayList<>();
        final ArrayList<Long> applicationTasks=new ArrayList<>();
        final Set<Long> ownedBlocks=java.util.concurrent.ConcurrentHashMap.newKeySet();
        boolean reportedExports;
        MethodHandle appSpawn,appKill,appRun;
        long voidType;
        final LinkedHashMap<String,Global> globals=new LinkedHashMap<>();
        final LinkedHashMap<String,Global> platformGlobals=new LinkedHashMap<>();
        final LinkedHashMap<String,RecordType> records=new LinkedHashMap<>();
        final Map<Long,Map<Integer,Attachment>> sourceAttachments=new LinkedHashMap<>();
        Set<String> externalRecordNames=Set.of();
        Global pendingGlobal;
        long initializedElements;
        long cc,token;
        int reads,compiled,errors,sourceBytes,sourceTextBytes,sourceFiles,registryDepth;
        long literalBytes;
        final boolean continuous;
        boolean eof,guestFailure;
        String diagnostic;
        Result last;
        DataHeap.Scope compilerScope;
        long compilerHeap;
        ProgramLinker.Publication pending;

        Session(DataHeap heap,Class<?> guest,Class<?> lexer,ProgramLinker program,
                ProgramLinker.Publication platform,long bitmap,long durableHeap,boolean continuous,
                GuestTerminal terminal,GuestEnvironment.Registry registry) throws ReflectiveOperationException {
            this.heap=heap; this.guest=guest; this.lexer=lexer; this.program=program; this.platform=platform; this.bitmap=bitmap;
            this.continuous=continuous;
            this.terminal=terminal;
            this.registry=registry;
            this.durableHeap=durableHeap;
            prompt=method(guest,"CmdLinePmt",long.class,0);
            stop=method(guest,"PromptStop",void.class,1);
            node=method(guest,"ExpressionNode",long.class,3);
            opcode=method(guest,"ExpressionOpcode",long.class,1);
            control=method(guest,"LoopOpcode",long.class,1);
            detail=method(guest,"LoopData",long.class,3);
            count=method(guest,"ExpressionCount",long.class,1);
            valid=method(guest,"FoldArenaOK",long.class,2);
            answer=method(guest,"PromptAnswer",long.class,1);
            typeInfo=method(lexer,"PromptTypeInfo",long.class,2);
            typeResolve=method(lexer,"PromptTypeResolve",long.class,4);
            recordNew=method(lexer,"PromptRecordNew",long.class,3);
            recordMember=method(lexer,"PromptRecordMember",void.class,7);
            try {
                long i64=(long)typeInfo.invokeExact(0L,19L), f64=(long)typeInfo.invokeExact(0L,18L);
                registerPlatform(this,"SqrI64",method(lexer,"SqrI64",long.class,1),
                                 new Parameter(i64,null,0),AirWordClass.Type.I64,
                                 List.of(new Parameter(i64,null,0)),List.of(AirWordClass.Type.I64),Map.of());
                registerPlatform(this,"Sqrt",MethodHandles.publicLookup().findStatic(Math.class,"sqrt",
                                 MethodType.methodType(double.class,double.class)),
                                 new Parameter(f64,null,0),AirWordClass.Type.F64,
                                 List.of(new Parameter(f64,null,0)),List.of(AirWordClass.Type.F64),Map.of());
                var lookup=MethodHandles.lookup();
                var word=AirWordClass.Type.I64;
                long bool=(long)typeInfo.invokeExact(0L,21L), u8=(long)typeInfo.invokeExact(0L,24L);
                var str=new Parameter(u8,null,1);
                var dft=lookup.findStatic(PromptHost.class,"registryDefault",
                    MethodType.methodType(long.class,long.class,long.class,long.class));
                var exe=lookup.findStatic(PromptHost.class,"registryExecute",
                    MethodType.methodType(long.class,long.class));
                registerPlatform(this,"RegDft",dft,new Parameter(bool,null,0),word,
                    List.of(str,str,new Parameter(bool,null,0)),List.of(word,word,word),Map.of(2,0L));
                registerPlatform(this,"RegExe",exe,new Parameter(i64,null,0),word,
                    List.of(str),List.of(word),Map.of());
                registerPlatform(this,"mp_cnt",lookup.findStatic(GuestScheduler.class,"cpuCount",
                    MethodType.methodType(long.class)),new Parameter(i64,null,0),word,
                    List.of(),List.of(),Map.of());

            } catch(ReflectiveOperationException e) {throw e;}
            catch(Throwable failure) {throw new IllegalStateException("Could not register managed HolyC platform math",failure);}
        }

        Result answer(long returned) throws Throwable {
            return new Result(returned,(long)answer.invokeExact(1L),
                (long)answer.invokeExact(2L),(long)answer.invokeExact(4L)!=0,
                Double.longBitsToDouble((long)answer.invokeExact(3L)));
        }

        void release() {
            if(pending!=null) pending.close();
            pending=null;
            token=0;
        }
    }

    /** Copy real compiler literal bytes into storage owned by this prompt.
     * Successful functions can retain them after the parser heap is retired. */
    private static final class LiveOperands implements CirLoopLowering.SourceOperands,AutoCloseable {
        private static final long MAX_LITERAL=1024*1024L, MAX_SESSION_LITERAL_BYTES=16*1024*1024L;
        private final Session session;
        private final List<Definition> definitions;
        private final ArrayList<Long> pending=new ArrayList<>();
        private record Indirect(List<AirWordClass.Type> arguments, AirWordClass.Type result) {}
        private record Variadic(int callee,List<AirWordClass.Type> extras) {}
        private final LinkedHashMap<Object,Definition> callAdapters=new LinkedHashMap<>();
        private long bytes;
        private boolean keep;

        LiveOperands(Session session) {
            this.session=session;
            definitions=allFunctions(session);
        }

        @Override public long codeToken(int slot) {
            if(slot>=definitions.size()) return 0;
            var fn=definitions.get(slot);
            if(fn.token()!=0 || session.variadicTargets.containsKey(fn.prototype().name())) return fn.token();
            // An addressable HCRT function is an ordinary typed guest
            // capability, with the same lifetime as live definitions.
            long token=publishCode(session,fn.prototype(),fn.handle());
            var bound=new Definition(fn.prototype(),fn.handle(),fn.returnType(),fn.parameters(),fn.defaults(),token);
            session.platformFunctions.put(fn.prototype().name(),bound);
            definitions.set(slot,bound);
            return token;
        }

        @Override public int indirectSlot(List<AirWordClass.Type> arguments, AirWordClass.Type result) throws Throwable {
            var key=new Indirect(arguments,result);
            int i=0;
            for(var prior:callAdapters.keySet()) {
                if(prior.equals(key)) return definitions.size()+i;
                i++;
            }
            if(definitions.size()+i+1>=CirLoopLowering.MODULE_SLOTS)
                throw new SourceFailure("Too many JVM call signatures");
            var signature=new StringBuilder();
            for(var t:arguments) signature.append(t==AirWordClass.Type.F64?'D':'J');
            signature.append(':').append(result==AirWordClass.Type.F64?'D':'J');
            var lookup=MethodHandles.lookup();
            var dispatch=lookup.findStatic(PromptHost.class,"invokeGuestToken",
                MethodType.methodType(long.class,ProgramLinker.class,ProgramLinker.CallType.class,long.class,long[].class));
            dispatch=MethodHandles.insertArguments(dispatch,0,session.program,
                new ProgramLinker.CallType(signature.toString())).asCollector(long[].class,arguments.size());
            var toBits=lookup.findStatic(Double.class,"doubleToRawLongBits",
                MethodType.methodType(long.class,double.class));
            for(int j=0;j<arguments.size();j++)
                if(arguments.get(j)==AirWordClass.Type.F64)
                    dispatch=MethodHandles.filterArguments(dispatch,j+1,toBits);
            if(result==AirWordClass.Type.F64) {
                var toDouble=lookup.findStatic(Double.class,"longBitsToDouble",
                    MethodType.methodType(double.class,long.class));
                dispatch=MethodHandles.filterReturnValue(dispatch,toDouble);
            }
            var types=new ArrayList<AirWordClass.Type>();
            types.add(AirWordClass.Type.I64);
            types.addAll(arguments);
            var prototype=new AirWordClass.Function("GuestIndirect"+i,types.size(),0,List.of(),List.of(),
                                                     result,types,List.of());
            callAdapters.put(key,new Definition(prototype,dispatch,null,List.of(),Map.of(),0));
            return definitions.size()+i;
        }

        @Override public int variadicSlot(int callee,List<AirWordClass.Type> fixed,
                List<AirWordClass.Type> extras,AirWordClass.Type result) throws Throwable {
            if(callee<0 || callee>=definitions.size()) throw new SourceFailure("Unknown variadic target");
            var fn=definitions.get(callee).prototype();
            var target=session.variadicTargets.get(fn.name());
            if(target==null || !fn.arguments().equals(fixed) || fn.result()!=result)
                throw new SourceFailure("Unbound variadic ABI for "+fn.name());
            var key=new Variadic(callee,extras);
            int i=0;
            for(var prior:callAdapters.keySet()) {
                if(prior.equals(key)) return definitions.size()+i;
                i++;
            }
            if(definitions.size()+i+1>=CirLoopLowering.MODULE_SLOTS)
                throw new SourceFailure("Too many JVM call signatures");
            var handle=target.asCollector(long[].class,extras.size());
            var toBits=MethodHandles.publicLookup().findStatic(Double.class,"doubleToRawLongBits",
                MethodType.methodType(long.class,double.class));
            for(int j=0;j<extras.size();j++)
                if(extras.get(j)==AirWordClass.Type.F64)
                    handle=MethodHandles.filterArguments(handle,fixed.size()+j,toBits);
            var types=new ArrayList<>(fixed);
            types.addAll(extras);
            var prototype=new AirWordClass.Function("GuestVariadic"+i,types.size(),0,List.of(),List.of(),
                                                     result,types,List.of());
            callAdapters.put(key,new Definition(prototype,handle,null,List.of(),Map.of(),0));
            return definitions.size()+i;
        }

        @Override public long stringLiteral(long source,long count) {
            if(count<0 || count>MAX_LITERAL || session.literalBytes+bytes+count+1>MAX_SESSION_LITERAL_BYTES)
                throw new SourceFailure("HolyC literal storage exceeds the JVM session budget");
            var from=session.heap.allocationTail(source);
            if(from==null || from.byteSize()<count)
                throw new IllegalStateException("HolyC literal points outside the active compiler heap");
            long address=DataHeap.calloc(count+1,session.durableHeap);
            if(address==0) throw new OutOfMemoryError("HolyC string literal");
            pending.add(address);
            bytes+=count+1;
            MemorySegment.copy(from,0,session.heap.allocation(address),0,count);
            return address;
        }

        void publish() {
            session.literalBytes+=bytes;
            keep=true;
        }

        @Override public void close() {
            if(!keep) for(long address:pending) DataHeap.free(address);
        }
    }

    private static long invokeGuestToken(ProgramLinker program,ProgramLinker.CallType type,
                                         long token,long[] arguments) {
        try {
            return program.invoke(token,type,arguments);
        } catch(ProgramLinker.InvalidCall rejected) {
            throw new SourceFailure("Invalid, stale, or wrong-signature guest callback");
        }
    }

    private record CompiledBody(AirWordClass.Function function,MethodHandle handle) {}

    private static CompiledBody compileBody(Session s,String name,int args,List<Long> locals,
            List<AirWordClass.Type> types,AirWordClass.Type result,long count,int frame) throws Throwable {
        try(var operands=new LiveOperands(s)) {
            var function=CirLoopLowering.lower(name,args,locals,types,result,
                s.cc,count,s.opcode,s.node,s.control,s.detail,frame,operands);
            var handle=emit(s,function,operands.callAdapters.values());
            operands.publish();
            return new CompiledBody(function,handle);
        } catch(UnsupportedOperationException rejected) {
            throw new SourceFailure(rejected.getMessage());
        }
    }

    private static long publishCode(Session s,AirWordClass.Function prototype,MethodHandle handle) {
        var id=NEXT.getAndIncrement();
        String symbol="$PromptFunction"+id;
        var carrier=new StringBuilder();
        for(var arg:prototype.arguments()) carrier.append(arg==AirWordClass.Type.F64?'D':'J');
        carrier.append(':').append(prototype.result()==AirWordClass.Type.F64?'D':'J');
        var publication=s.program.publish(new ProgramLinker.Definition("prompt.function."+id,
            Map.of(symbol,new ProgramLinker.Code(handle,carrier.toString())),Map.of()));
        long token=publication.exportToken(symbol);
        s.code.add(publication);
        return token;
    }

    /** A managed descriptor and an exact typed method constitute a binding.
     * No native symbol lookup or host address can be supplied by HolyC source. */
    private static void registerPlatform(Session s,String name,MethodHandle target,Parameter returnType,
                                         AirWordClass.Type result,List<Parameter> params,
                                         List<AirWordClass.Type> arguments,Map<Integer,Long> defaults) {
        if(s.platformFunctions.containsKey(name) || s.platformFunctions.size()>=CirLoopLowering.MODULE_SLOTS-24-1 ||
            params.size()!=arguments.size() || params.size()>16 ||
            defaults.keySet().stream().anyMatch(i->i<0 || i>=params.size()))
            throw new IllegalArgumentException("Invalid HolyC platform signature for "+name);
        var signature=MethodType.methodType(result==AirWordClass.Type.F64?double.class:long.class,
            arguments.stream().map(t->t==AirWordClass.Type.F64?double.class:long.class).toArray(Class<?>[]::new));
        if(!signature.equals(target.type()))
            throw new IllegalArgumentException("Wrong managed target descriptor for "+name);
        var prototype=new AirWordClass.Function(name,params.size(),0,List.of(),List.of(),result,arguments,List.of());
        s.platformFunctions.put(name,new Definition(prototype,target,returnType,params,defaults,0));
    }

    private static Parameter parameter(KernelExports.Type type) {
        return new Parameter(type.raw(),type.raw()==9?type.name():null,type.depth());
    }

    private static AirWordClass.Type carrier(KernelExports.Type type) {
        return type.carrier()==double.class?AirWordClass.Type.F64:AirWordClass.Type.I64;
    }

    // AIR imports + at most 24 session definitions + the body must fit in
    // AirWordClass's 4096-slot module. Only addresses allocated to HolyC
    // callers may be released, not arbitrary task or compiler allocations.
    private static long allocationHeap(Session s,long task) {
        return task==0?s.durableHeap:task;
    }

    private static long rememberAllocation(Session s,long address) {
        if(address!=0 && !s.ownedBlocks.add(address))
            throw new IllegalStateException("Duplicate live HolyC allocation");
        return address;
    }

    private static void freeAllocation(Session s,long address) {
        if(address==0) return;
        if(!s.ownedBlocks.remove(address))
            throw new SourceFailure("Free requires a live application allocation");
        DataHeap.free(address);
    }

    private static long spriteTransform(Session s,MethodHandle transform,long source,long matrix) throws Throwable {
        try(var scope=s.heap.enter(s.durableHeap)) {
            return rememberAllocation(s,(long)transform.invokeExact(source,matrix));
        }
    }

    private static long spriteInterpolate(Session s,MethodHandle interpolate,double factor,long first,long second)
                                         throws Throwable {
        try(var scope=s.heap.enter(s.durableHeap)) {
            return rememberAllocation(s,(long)interpolate.invokeExact(factor,first,second));
        }
    }

    private static void registerExport(Session s,KernelExports.Target target) throws ReflectiveOperationException {
        var fn=target.signature();
        var handle=target.handle();
        if(fn.name().equals("MAlloc") || fn.name().equals("CAlloc") ||
             fn.name().startsWith("Mat4x4") && fn.name().endsWith("New")) {
            var lookup=MethodHandles.lookup();
            var unary=MethodType.methodType(long.class,Session.class,long.class);
            var heap=lookup.findStatic(PromptHost.class,"allocationHeap",unary).bindTo(s);
            var owned=lookup.findStatic(PromptHost.class,"rememberAllocation",unary).bindTo(s);
            handle=MethodHandles.filterArguments(handle,fn.args().size()-1,heap);
            handle=MethodHandles.filterReturnValue(handle,owned);
        } else if(fn.name().equals("SpriteTransform") || fn.name().equals("SpriteInterpolate")) {
            var method=fn.name().equals("SpriteTransform")?"spriteTransform":"spriteInterpolate";
            var wrapper=MethodHandles.lookup().findStatic(PromptHost.class,method,
                handle.type().insertParameterTypes(0,Session.class,MethodHandle.class));
            handle=MethodHandles.insertArguments(wrapper,0,s,handle);
        }
        registerPlatform(s,fn.name(),handle,parameter(fn.result()),carrier(fn.result()),
            fn.args().stream().map(PromptHost::parameter).toList(),
            fn.args().stream().map(PromptHost::carrier).toList(),fn.defaults());
    }

    private static void registerKernelContext(Session s) throws Throwable {
        try {
            Class.forName("HolyCKernelTypes",false,s.guest.getClassLoader());
        } catch(ClassNotFoundException noKernelTypes) {
            return;
        }
        var lookup=MethodHandles.lookup();
        for(var target:KernelExports.scalars()) registerExport(s,target);
        KernelTypes.verifyQueueLayout();
        for(var name:List.of("MemCpy","MemCmp","MemSet","MemSetU16","MemSetU32","MemSetU64","MemSetI64",
                             "QueInit","QueIns","QueInsRev","QueRem","QueCnt","QueSize",
                             "Bt","Bts","Btr","Btc","LBts","LBtr","LBtc","LBEqu")) {
            String method=switch(name) {
            case "MemSetI64" -> "MemSetU64";
            case "LBts","LBtr","LBtc" -> name.substring(1);
            default -> name;
            };
            registerExport(s,KernelExports.target(name,lookup.findStatic(LiveDataMemory.class,method,
                KernelExports.signature(name).descriptor())));
        }
        for(var name:List.of("MAlloc","CAlloc","MSize")) {
            var method=lookup.findStatic(DataHeap.class,name.toLowerCase(Locale.ROOT),KernelExports.signature(name).descriptor());
            registerExport(s,KernelExports.target(name,method));
        }
        registerExport(s,KernelExports.target("Free",lookup.findStatic(PromptHost.class,"freeAllocation",
            MethodType.methodType(void.class,Session.class,long.class)).bindTo(s)));
        var result=MethodType.methodType(long.class);
        long pointer=(long)s.typeInfo.invokeExact(0L,20L);
        registerPlatform(s,"Fs",lookup.findStatic(PromptHost.class,"currentTask",result),
                         new Parameter(pointer,"CTask",1),AirWordClass.Type.I64,List.of(),List.of(),Map.of());
        registerPlatform(s,"Gs",lookup.findStatic(PromptHost.class,"currentCpu",result),
                         new Parameter(pointer,"CCPU",1),AirWordClass.Type.I64,List.of(),List.of(),Map.of());
    }

    private static long currentTask() { return TaskContext.load(0,FS); }
    private static long currentCpu() { return TaskContext.load(1,0xf8); }

    private static void registerDesktop(Session s,long i64,long f64) throws Throwable {
        Class<?> raster;
        try {
            Class.forName("HolyCKernelTypes",false,s.guest.getClassLoader());
            raster=Class.forName("HcrtGamePrimitives",false,s.guest.getClassLoader());
        } catch(ClassNotFoundException noDesktop) {
            return;
        }
        var lookup=MethodHandles.publicLookup();
        for(var target:KernelExports.desktop(s.guest.getClassLoader(),raster)) registerExport(s,target);
        for(var target:KernelExports.raster(s.guest.getClassLoader())) registerExport(s,target);
        for(var target:KernelExports.sprites(s.guest.getClassLoader())) registerExport(s,target);
        var method=lookup.findStatic(raster,"GrCircle",
                    MethodType.methodType(long.class,long.class,long.class,long.class,long.class,
                                          long.class,double.class,double.class));
        long pointer=(long)s.typeInfo.invokeExact(0L,20L), bool=(long)s.typeInfo.invokeExact(0L,21L);
        var word=AirWordClass.Type.I64;
        var fp=AirWordClass.Type.F64;
        var integer=new Parameter(i64,null,0);
        var real=new Parameter(f64,null,0);
        var clock=Class.forName("HcrtGameClock",false,s.guest.getClassLoader());
        registerExport(s,KernelExports.target("tS",lookup.findStatic(clock,"tS",
            KernelExports.signature("tS").descriptor())));
        registerExport(s,KernelExports.target("Blink",lookup.findStatic(clock,"Blink",
            KernelExports.signature("Blink").descriptor())));
        registerExport(s,KernelExports.target("Wrap",lookup.findStatic(raster,"Wrap",
            KernelExports.signature("Wrap").descriptor())));
        registerExport(s,KernelExports.target("Abs",lookup.findStatic(raster,"Abs",
            KernelExports.signature("Abs").descriptor())));
        registerExport(s,KernelExports.target("GrCircle",method));
        long voidType=(long)s.typeInfo.invokeExact(0L,17L);
        var sleep=lookup.findStatic(raster,"Sleep",MethodType.methodType(void.class,long.class));
        registerPlatform(s,"Sleep",MethodHandles.filterReturnValue(sleep,MethodHandles.constant(long.class,0L)),
            new Parameter(voidType,null,0),word,List.of(integer),List.of(word),Map.of());
        registerExport(s,KernelExports.target("Yield",lookup.findStatic(GuestScheduler.class,"yieldTask",
            KernelExports.signature("Yield").descriptor())));
        var random=MethodType.methodType(long.class);
        long u16=(long)s.typeInfo.invokeExact(0L,22L), i32=(long)s.typeInfo.invokeExact(0L,23L);
        registerPlatform(s,"RandU16",lookup.findStatic(raster,"RandU16",random),
            new Parameter(u16,null,0),word,List.of(),List.of(),Map.of());
        registerPlatform(s,"RandI32",lookup.findStatic(raster,"RandI32",random),
            new Parameter(i32,null,0),word,List.of(),List.of(),Map.of());
        var settings=Class.forName("HcrtGameSettings",false,s.guest.getClassLoader());
        var settingsArgs=List.of(new Parameter(pointer,"CTask",1),integer);
        var settingsCarriers=List.of(word,word);
        var settingsDefaults=Map.of(0,0L,1,0L);
        var push=lookup.findStatic(settings,"SettingsPush",MethodType.methodType(long.class,long.class,long.class));
        registerPlatform(s,"SettingsPush",push,new Parameter(pointer,"CTaskSettings",1),word,
            settingsArgs,settingsCarriers,settingsDefaults);
        var pop=lookup.findStatic(settings,"SettingsPop",MethodType.methodType(void.class,long.class,long.class));
        registerPlatform(s,"SettingsPop",MethodHandles.filterReturnValue(pop,MethodHandles.constant(long.class,0L)),
            new Parameter(voidType,null,0),word,settingsArgs,settingsCarriers,settingsDefaults);
        s.voidType=voidType;
        var graphics=Class.forName("aiwnios.runtime.HcrtGraphics",false,s.guest.getClassLoader());
        for(var pair:Map.of("DCNew","createDevice", "DCAlias","aliasDevice", "DCDel","deleteDevice",
                            "DCDepthBufAlloc","allocateDeviceDepth","DCDepthBufRst","resetDeviceDepth",
                            "DCFill","fillDevice").entrySet()) {
            var name=pair.getKey();
            registerExport(s,KernelExports.target(name,lookup.findStatic(graphics,pair.getValue(),
                KernelExports.signature(name).descriptor())));
        }
        for(var name:List.of("Snd","SndRst","Beep","SndTaskEndCB","MusicSettingsRst","Play","Refresh","AutoComplete","WinBorder","WinMax","MenuPush","MenuPop")) {
            var fn=KernelExports.signature(name);
            MethodHandle handle;
            if(name.equals("Play")) {
                var checked=lookup.findStatic(graphics,"settingsPlay",fn.descriptor());
                var diagnostic=MethodHandles.lookup().findStatic(PromptHost.class,"rejectScore",
                    MethodType.methodType(void.class,IllegalArgumentException.class));
                handle=MethodHandles.catchException(checked,IllegalArgumentException.class,diagnostic);
            } else handle=lookup.findStatic(settings,name,fn.descriptor());
            registerExport(s,KernelExports.target(name,handle));
        }
        for(var pair:Map.of("Exit","settingsExit","Kill","settingsKill","PutExcept","settingsPutExcept").entrySet()) {
            var fn=KernelExports.signature(pair.getKey());
            registerExport(s,KernelExports.target(fn.name(),lookup.findStatic(graphics,pair.getValue(),fn.descriptor())));
        }
        var input=Class.forName("HcrtGameInput",false,s.guest.getClassLoader());
        var scan=KernelExports.signature("ScanKey");
        registerExport(s,KernelExports.target(scan.name(),lookup.findStatic(input,scan.name(),scan.descriptor())));
        var localLookup=MethodHandles.lookup();
        var queDel=KernelExports.signature("QueDel");
        var checkedQueue=localLookup.findStatic(PromptHost.class,"queueDelete",
            queDel.descriptor().insertParameterTypes(0,Session.class)).bindTo(s);
        registerExport(s,KernelExports.target(queDel.name(),checkedQueue));
        var print=KernelExports.signature("Print",true);
        var text=localLookup.findStatic(PromptHost.class,"print",
            print.descriptor().appendParameterTypes(long[].class).insertParameterTypes(0,Session.class)).bindTo(s);
        registerVariadic(s,print,MethodHandles.filterReturnValue(text,MethodHandles.constant(long.class,0L)));
        var chars=KernelExports.signature("PutChars");
        var packed=localLookup.findStatic(PromptHost.class,"putChars",
            chars.descriptor().insertParameterTypes(0,Session.class)).bindTo(s);
        registerExport(s,KernelExports.target(chars.name(),packed));
        var grPrint=KernelExports.signature("GrPrint",true);
        var put=lookup.findStatic(graphics,"grPrintText",
            MethodType.methodType(long.class,long.class,long.class,long.class,byte[].class));
        var adapter=localLookup.findStatic(PromptHost.class,"grPrint",
            grPrint.descriptor().appendParameterTypes(long[].class)
                .insertParameterTypes(0,Session.class,MethodHandle.class));
        registerVariadic(s,grPrint,MethodHandles.insertArguments(adapter,0,s,put));
        var regWrite=KernelExports.signature("RegWrite",true);
        var rewrite=localLookup.findStatic(PromptHost.class,"registryWrite",
            regWrite.descriptor().appendParameterTypes(long[].class).insertParameterTypes(0,Session.class)).bindTo(s);
        registerVariadic(s,regWrite,rewrite);
        var globals=(Map<?,?>)lookup.findStatic(graphics,"promptGlobals",MethodType.methodType(Map.class)).invokeExact();
        for(var item:Map.of("winmgr","CWinMgrGlbls","cnts","CCntsGlbls","music","CMusicGlbls").entrySet()) {
            Long address=(Long)globals.get(item.getKey());
            if(address==null) continue;
            var type=new Parameter(pointer,item.getValue(),0);
            s.platformGlobals.put(item.getKey(),new Global(item.getKey(),address,type,List.of(),1,
                KernelTypes.recordBytes(item.getValue()),word,Map.of()));
        }
        var longs=MethodType.methodType(long.class,long.class,long.class,long.class,long.class,long.class,
                                       long.class,long.class);
        s.appSpawn=lookup.findStatic(graphics,"applicationSpawn",longs.insertParameterTypes(1,MethodHandle.class));
        s.appKill=lookup.findStatic(graphics,"settingsKill",
            MethodType.methodType(long.class,long.class,long.class,long.class));
        var local=MethodHandles.lookup();
        s.appRun=local.findStatic(PromptHost.class,"runApplication",
            MethodType.methodType(void.class,ProgramLinker.class,long.class,long.class));
        var spawn=local.findStatic(PromptHost.class,"spawn",longs.insertParameterTypes(0,Session.class)).bindTo(s);
        var task=new Parameter(pointer,"CTask",1);
        var opaque=new Parameter(pointer,null,1);
        long runnable=(long)method(Class.forName("HcrtCompiledTask"),"Layout",long.class,1).invokeExact(22L);
        registerPlatform(s,"Spawn",spawn,task,word,List.of(opaque,opaque,opaque,integer,task,integer,integer),
                         java.util.Collections.nCopies(7,word),Map.of(1,0L,2,0L,3,-1L,4,0L,5,0L,6,runnable));
        Class<?> doc;
        try {doc=Class.forName("HcrtCompiledDolDoc",false,s.guest.getClassLoader());}
        catch(ClassNotFoundException noDolDoc) {return;}
        var document=new Parameter(pointer,"CDoc",1);
        var boolType=new Parameter(bool,null,0);
        var cursor=lookup.findStatic(doc,"DocCursor",MethodType.methodType(long.class,long.class,long.class));
        registerPlatform(s,"DocCursor",cursor,boolType,word,List.of(boolType,document),
            settingsCarriers,settingsDefaults);
        var clear=lookup.findStatic(doc,"DocClear",MethodType.methodType(void.class,long.class,long.class));
        registerPlatform(s,"DocClear",MethodHandles.filterReturnValue(clear,MethodHandles.constant(long.class,0L)),
            new Parameter(voidType,null,0),word,List.of(document,boolType),settingsCarriers,settingsDefaults);
        var getChar=lookup.findStatic(input,"GetChar",MethodType.methodType(long.class,long.class,long.class,long.class));
        registerPlatform(s,"GetChar",getChar,integer,word,List.of(new Parameter(i64,null,1),boolType,boolType),
                         List.of(word,word,word),Map.of(0,0L,1,1L,2,0L));
    }

    private static void runApplication(ProgramLinker linker,long token,long argument) {
        linker.invoke(token,TASK_ENTRY,argument);
    }

    private static long spawn(Session s,long target,long argument,long name,long cpu,long parent,long stack,long flags)
            throws Throwable {
        if(current()!=s) throw new IllegalStateException("Spawn requires the defining HolyC session");
        var callback=s.definitions.values().stream().filter(fn->fn.token()==target).findFirst().orElse(null);
        if(callback==null || callback.returnType().raw()!=s.voidType ||
           !callback.handle().type().equals(MethodType.methodType(long.class,long.class)))
            throw new SourceFailure("Spawn requires a live HolyC U0 single-word task entry");
        if(s.applicationTasks.size()>=256) throw new SourceFailure("Too many application tasks in this JVM session");
        var run=MethodHandles.insertArguments(s.appRun,0,s.program,target);
        long task=(long)s.appSpawn.invokeExact(target,run,argument,name,cpu,parent,stack,flags);
        if(task!=0) s.applicationTasks.add(task);
        return task;
    }

    private static void retireApplications(Session s) throws Throwable {
        // Child stacks can hold function capabilities and literal addresses.
        // Revoke neither until the children have unwound or already exited.
        if(s.appKill!=null) for(long task:s.applicationTasks.reversed()) {
            long ignored=(long)s.appKill.invokeExact(task,1L,0L);
        }
    }

    private static void registerVariadic(Session s,KernelExports.Prototype fn,MethodHandle adapter)
            throws ReflectiveOperationException {
        registerExport(s,new KernelExports.Target(fn,adapter.asCollector(long[].class,0)));
        s.variadicTargets.put(fn.name(),adapter);
    }

    private static void queueDelete(Session s,long head,long unlink) {
        var nodes=new java.util.LinkedHashSet<Long>();
        long link=LiveDataMemory.load(head,8);
        while(link!=head) {
            if(nodes.size()>=65536 || !s.ownedBlocks.contains(link) || !nodes.add(link))
                throw new SourceFailure("QueDel needs an owned, closed queue");
            if(s.heap.allocation(link).byteSize()<16)
                throw new SourceFailure("QueDel needs complete queue nodes");
            link=LiveDataMemory.load(link,8);
        }
        if(unlink!=0) LiveDataMemory.QueInit(head);
        for(long address:nodes) freeAllocation(s,address);
    }

    private static void print(Session s,long format,long[] args) throws Throwable {
        output(s,new String(formatScalarFields(s,"Print",format,args),StandardCharsets.ISO_8859_1));
    }

    private static void putChars(Session s,long chars) throws Throwable {
        var text=new StringBuilder(8);
        for(;chars!=0;chars>>>=8)
            if((chars&255)!=0) text.append((char)(chars&255));
        output(s,text.toString());
    }

    private static long registryWrite(Session s,long path,long format,long[] args) {
        try {
            return s.registry.write(text(s,path),formatScalarFields(s,"RegWrite",format,args))?1:0;
        } catch(IllegalArgumentException rejected) {
            if(rejected instanceof SourceFailure failure) throw failure;
            throw new SourceFailure("RegWrite: "+rejected.getMessage());
        }
    }

    /** Bridge common HolyC scalar printf fields to the guest glyph renderer. */
    private static long grPrint(Session s,MethodHandle draw,long dc,long x,long y,long format,long[] args)
            throws Throwable {
        try {
            return (long)draw.invokeExact(dc,x,y,formatScalarFields(s,"GrPrint",format,args));
        } catch(IllegalArgumentException rejected) {
            if(rejected instanceof SourceFailure failure) throw failure;
            throw new SourceFailure("GrPrint: "+rejected.getMessage());
        }
    }

    private static byte[] formatScalarFields(Session s,String name,long format,long[] args) {
        var bytes=cString(s,format);
        if(bytes.length>4096) throw new SourceFailure(name + " format is too long");
        var spec=new String(bytes,0,bytes.length-1,StandardCharsets.ISO_8859_1);
        var text=new StringBuilder();
        int arg=0;
        for(int i=0;i<spec.length();i++) {
            char c=spec.charAt(i);
            if(c!='%') {text.append(c); continue;}
            int first=i++;
            if(i==spec.length()) throw new SourceFailure("Incomplete " + name + " format");
            if(spec.charAt(i)=='%') {text.append('%'); continue;}
            if(spec.charAt(i)=='-') i++;
            if(i<spec.length() && spec.charAt(i)=='0') i++;
            long width=0,precision=0;
            while(i<spec.length() && spec.charAt(i)>='0' && spec.charAt(i)<='9') {
                width=width*10+spec.charAt(i++)-'0';
                if(width>256) throw new SourceFailure(name + " field is too wide");
            }
            if(i<spec.length() && spec.charAt(i)=='.') {
                i++;
                while(i<spec.length() && spec.charAt(i)>='0' && spec.charAt(i)<='9') {
                    precision=precision*10+spec.charAt(i++)-'0';
                    if(precision>18) throw new SourceFailure(name + " precision is too large");
                }
            }
            if(i>=spec.length() || arg>=args.length)
                throw new SourceFailure("Missing " + name + " argument or conversion");
            long bits=args[arg++];
            Object value=switch(spec.charAt(i)) {
                case 'd','x','X','o' -> (Long)bits;
                case 'f','e','E','g','G' -> (Double)Double.longBitsToDouble(bits);
                case 'c' -> (Character)(char)(bits&255);
                case 's' -> {
                    if(bits==0) yield "";
                    var str=cString(s,bits);
                    if(str.length>4096) throw new SourceFailure(name + " string is too long");
                    yield new String(str,0,str.length-1,StandardCharsets.ISO_8859_1);
                }
                default -> throw new SourceFailure("Unsupported " + name + " format: %"+spec.charAt(i));
            };
            try {
                text.append(String.format(Locale.ROOT,spec.substring(first,i+1),value));
            } catch(java.util.IllegalFormatException invalid) {
                throw new SourceFailure(name+": "+invalid.getMessage());
            }
            if(text.length()>8192) throw new SourceFailure(name + " output is too long");
        }
        return text.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static void rejectScore(IllegalArgumentException invalid) {
        throw new SourceFailure(invalid.getMessage());
    }

    private static long registryDefault(long path,long value,long adam) {
        Session s=current();
        if(adam!=0) throw new SourceFailure("JVM user registry cannot execute defaults in Adam");
        try {
            byte[] source=cString(s,value);
            return s.registry.defineDefault(text(s,path),java.util.Arrays.copyOf(source,source.length-1))?1:0;
        } catch(IllegalArgumentException invalid) {throw new SourceFailure(invalid.getMessage());}
    }

    private static long registryExecute(long path) throws Throwable {
        Session s=current();
        byte[] source;
        try {source=s.registry.source(text(s,path));}
        catch(IllegalArgumentException invalid) {throw new SourceFailure(invalid.getMessage());}
        if(source.length==0) return 0;
        if(s.cc==0 || s.registryDepth>=4 || s.pendingGlobal!=null)
            throw new SourceFailure("Nested HolyC registry execution exceeds its supported context");
        long outer=s.cc, outerToken=s.token, queue=(long)s.answer.invokeExact(7L);
        var outerCode=s.pending;
        var outerLast=s.last;
        int outerCompiled=s.compiled;
        long nested=HolyCLexHost.nested(s.lexer,source);
        method(s.lexer,"PromptBorrowHash",void.class,2).invokeExact(nested,outer);
        // Share the live compiler heap. Added hash records must survive until
        // the outer include completes; the parent compiler owns them.
        var insert=method(s.guest,"QueIns",void.class,2);
        var remove=method(s.guest,"QueRem",void.class,1);
        insert.invokeExact(nested,queue);
        s.cc=nested;
        s.pending=null;
        s.token=0;
        s.registryDepth++;
        try {
            LoopHost.Lex(nested);
            return (long)method(s.guest,"ExeCmdLine",long.class,1).invokeExact(nested);
        } finally {
            s.registryDepth--;
            try {s.release();}
            finally {
                try {remove.invokeExact(nested);}
                finally {
                    s.cc=outer;
                    s.pending=outerCode;
                    s.token=outerToken;
                    s.last=outerLast;
                    s.compiled=outerCompiled;
                }
            }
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
        if(s.reads++==0 || s.continuous) {
            LoopHost.resetTokenBudget();
            long input=(long)s.prompt.invokeExact();
            if(!s.eof) return input;
            DataHeap.free(input);
        }
        // The guest lexer needs an owned NUL buffer even when the host is at EOF.
        s.stop.invokeExact(s.cc);
        return DataHeap.calloc(1,0);
    }

    public static long getStr(long message,long dft,long flags) throws Throwable {
        var s=current();
        if(!s.continuous) return s.platform.invokeImport("input",message);
        long line=s.terminal==null ? GuestHostIO.readTerminalLine(message) : s.terminal.read(message,dft,flags);
        if(line!=0) return line;
        s.eof=true;
        return DataHeap.calloc(1,0); // Keep the original CmdLinePmt's NUL string contract.
    }

    /** Optional working-directory decoration is absent in this bounded frontend. */
    public static long noDirectory(long task,long memTask) { return 0; }

    /** Format only the actual CmdLinePmt result/status messages. */
    public static void print(long format,long[] args) throws Throwable {
        Session s=current();
        String spec=text(s,format);
        String rendered=switch(spec) {
            case ">" -> { requireArgs(args,0); yield spec; }
            case "%s" -> { requireArgs(args,1); yield text(s,args[0]); }
            case "%8.6fs\n" -> {
                requireArgs(args,1);
                yield String.format(Locale.ROOT,spec,Double.longBitsToDouble(args[0]));
            }
            case "%8.6fs ansf=%15.7g\n" -> {
                requireArgs(args,2);
                yield String.format(Locale.ROOT,spec,Double.longBitsToDouble(args[0]),
                    Double.longBitsToDouble(args[1]));
            }
            case "%8.6fs ans=0x%08X=%d\n" -> {
                requireArgs(args,3);
                yield String.format(Locale.ROOT,spec,Double.longBitsToDouble(args[0]),args[1],args[2]);
            }
            default -> throw new UnsupportedOperationException("Unbound HolyC prompt format: "+spec);
        };
        output(s,rendered);
    }

    private record Attachment(int end,byte[] bytes) {}
    private static final java.util.regex.Pattern INSERT_BIN=java.util.regex.Pattern.compile(
        "\\$IB(?:[ \t]*,[ \t]*\"[^\"\\r\\n]*\")?[ \t]*,[ \t]*BI[ \t]*=[ \t]*([0-9]{1,10})[ \t]*\\$",
        java.util.regex.Pattern.CASE_INSENSITIVE);

    /** A source DolDoc stores raw binary bins after its first NUL. Their
     * serialized interval is CDocBin.start..end: four little-endian U32
     * words, followed by size bytes. Source text is never rewritten. */
    private static Map<Integer,Attachment> sourceAttachments(byte[] source,int text) {
        var tags=INSERT_BIN.matcher(new String(source,0,text,StandardCharsets.ISO_8859_1));
        if(!tags.find()) return Map.of();
        if(text==source.length) throw new SourceFailure("Missing DolDoc binary attachment table");
        var data=java.nio.ByteBuffer.wrap(source,text+1,source.length-text-1)
            .slice().order(java.nio.ByteOrder.LITTLE_ENDIAN);
        var bins=new LinkedHashMap<Integer,byte[]>();
        while(data.hasRemaining()) {
            if(data.remaining()<16 || bins.size()>=4096)
                throw new SourceFailure("Invalid DolDoc binary attachment header");
            int number=data.getInt();
            data.getInt(); // flags
            int size=data.getInt();
            data.getInt(); // use count
            if(number==0 || size<0 || size>LiveOperands.MAX_LITERAL || size>data.remaining() || bins.containsKey(number))
                throw new SourceFailure("Invalid or duplicated DolDoc binary attachment");
            var bytes=new byte[size];
            data.get(bytes);
            bins.put(number,bytes);
        }
        var references=new LinkedHashMap<Integer,Attachment>();
        do {
            int number;
            try {number=Integer.parseUnsignedInt(tags.group(1));}
            catch(NumberFormatException invalid) {throw new SourceFailure("Invalid DolDoc binary attachment number");}
            var bytes=bins.get(number);
            if(bytes==null) throw new SourceFailure("Missing DolDoc binary attachment "+Integer.toUnsignedString(number));
            references.put(tags.start(),new Attachment(tags.end(),bytes));
        } while(tags.find());
        return references;
    }

    /** Return the actual guest token payload when the original lexer is
     * positioned on a validated binary tag in its current source buffer. */
    public static long attachmentToken(long cc,long buffer,long cursor,long out) {
        Session s=ACTIVE.get();
        if(s==null || s.cc!=cc) return 0;
        var source=s.sourceAttachments.get(buffer);
        long offset=cursor-buffer;
        if(source==null || offset<0 || offset>Integer.MAX_VALUE) return 0;
        var attachment=source.get((int)offset);
        if(attachment==null) return 0;
        int size=attachment.bytes().length;
        long payload=DataHeap.calloc(size+1L,0);
        if(payload==0) throw new OutOfMemoryError("HolyC binary attachment token");
        var packet=s.heap.allocation(out);
        MemorySegment.copy(MemorySegment.ofArray(attachment.bytes()),0,s.heap.allocation(payload),0,size);
        packet.setAtIndex(LONG,0,payload);
        packet.setAtIndex(LONG,1,size);
        packet.setAtIndex(LONG,2,buffer+attachment.end());
        return 1;
    }

    public static void forgetAttachments(long buffer) {
        Session s=ACTIVE.get();
        if(s!=null) s.sourceAttachments.remove(buffer);
    }

    public static void readInclude(long cc,long filename,long parent) throws Throwable {
        Session s=current();
        if(s.cc!=cc) throw new IllegalStateException("File inclusion from another compiler context");
        if(++s.sourceFiles>64) throw new SourceFailure("HolyC include file budget exhausted");
        String name=text(s,filename);
        String current=parent==0?null:text(s,parent);
        GuestHostIO.SourceFile file;
        try {
            file=GuestHostIO.readSource(name,current,(4<<20)-s.sourceBytes);
        } catch(java.io.IOException | IllegalArgumentException rejected) {
            throw new SourceFailure(rejected.getMessage());
        }
        byte[] source=file.content();
        int text=0;
        while(text<source.length && source[text]!=0) text++;
        var attachments=sourceAttachments(source,text);
        long bytes=DataHeap.calloc(source.length+1L,0);
        if(bytes==0) throw new OutOfMemoryError("HolyC include buffer");
        long includeName=0;
        try {
            MemorySegment.copy(MemorySegment.ofArray(source),0,s.heap.allocation(bytes),0,source.length);
            includeName=allocateString(s,file.name());
            method(s.lexer,"LexIncludeStr",void.class,4).invokeExact(cc,includeName,bytes,1L);
            if(!attachments.isEmpty()) s.sourceAttachments.put(bytes,attachments);
            s.sourceBytes+=source.length;
            s.sourceTextBytes+=text;
            LoopHost.mountedSourceBudget(s.sourceTextBytes);
        } catch(Throwable failure) {
            DataHeap.free(bytes);
            throw failure;
        } finally { if(includeName!=0) DataHeap.free(includeName); }
        // Ownership of the file buffer transferred to the original LexFilePop.
    }

    private static long allocateString(Session s,String value) {
        byte[] data=(value+'\0').getBytes(StandardCharsets.UTF_8);
        long address=DataHeap.calloc(data.length,0);
        if(address==0) throw new OutOfMemoryError("HolyC source name");
        MemorySegment.copy(MemorySegment.ofArray(data),0,s.heap.allocation(address),0,data.length);
        return address;
    }

    public static long sourceLink(long file,long line) {
        Session s=current();
        return allocateString(s,"FL:"+(file==0?"<prompt>":text(s,file))+","+line);
    }

    private static void requireArgs(long[] args,int count) {
        if(args.length!=count) throw new IllegalStateException("Unexpected HolyC prompt varargs");
    }

    private static void output(Session s,String rendered) throws Throwable {
        byte[] text=(rendered+'\0').getBytes(StandardCharsets.UTF_8);
        long copy=DataHeap.calloc(text.length,0);
        try {
            MemorySegment.copy(MemorySegment.ofArray(text),0,s.heap.allocation(copy),0,text.length);
            if(s.terminal==null) s.platform.invokeImport("output",copy);
            else s.terminal.write(copy);
        } finally { DataHeap.free(copy); }
    }

    private static String text(Session s,long address) {
        byte[] chars=cString(s,address);
        return new String(chars,0,chars.length-1,StandardCharsets.UTF_8);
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
        Session s=ACTIVE.get();
        if(s==null) return LoopHost.compare(a,b);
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

    public static void parserError(long cc,long message) {
        Session s=ACTIVE.get();
        if(s==null) {
            // The one-file image shares parser bytecode with embedded modules,
            // which report ordinary compile errors rather than terminal exceptions.
            LoopHost.LexExcept(cc,message);
            return;
        }
        if(cc!=s.cc) throw new IllegalStateException("Compiler diagnostic from another task");
        throw new SourceFailure(message==0 ? "HolyC parser rejected source" : text(s,message).strip());
    }

    public static void compilerThrow(long reason,long noLog) {
        if(reason!=COMPILER) throw new IllegalStateException("Unbound HolyC exception "+reason);
        throw new SourceFailure("HolyC parser rejected source");
    }

    public static long functionSlot(long nameAddress) {
        Session s=current();
        String name=text(s,nameAddress);
        if(!s.continuous) throw new SourceFailure("Definitions require a continuous terminal");
        if(s.platformFunctions.containsKey(name) || s.definitions.containsKey(name) || s.globals.containsKey(name))
            throw new SourceFailure("Prompt symbol already defined");
        if(s.definitions.size()>=24) throw new SourceFailure("Too many functions in the terminal scope");
        return s.platformFunctions.size()+s.definitions.size()+1L;
    }

    private static void bindSymbol(Session s,MethodHandle bind,String label,long slot,long argc,long shape) throws Throwable {
        byte[] utf8=(label+'\0').getBytes(StandardCharsets.UTF_8);
        long name=DataHeap.calloc(utf8.length,0);
        try {
            MemorySegment.copy(MemorySegment.ofArray(utf8),0,s.heap.allocation(name),0,utf8.length);
            bind.invokeExact(s.cc,name,slot,argc,shape);
        } finally { DataHeap.free(name); }
    }

    private static Parameter parameter(Session s,long address) throws Throwable {
        if(address==0) throw new SourceFailure("Missing HolyC parameter type");
        long raw=(long)s.typeInfo.invokeExact(address,1L);
        long depth=(long)s.typeInfo.invokeExact(address,2L);
        long name=(long)s.typeInfo.invokeExact(address,0L);
        if(raw==(long)s.typeInfo.invokeExact(0L,20L) ||
           (name!=0 && s.externalRecordNames.contains(text(s,name)))) {
            if(name==0) throw new SourceFailure("Unnamed record types are not persistent in the prompt");
            return new Parameter(raw,text(s,name),depth);
        }
        if(raw<1 || raw>10) throw new SourceFailure("Unsupported prompt argument type");
        return new Parameter(raw,null,depth);
    }

    /** Snapshot actual compiler members; retain no pointers from that context. */
    private static void recordType(Session s,Parameter type,long address,
                                   Map<String,RecordType> captured) throws Throwable {
        if(type.name()==null || s.externalRecordNames.contains(type.name()) ||
                s.records.containsKey(type.name()) || captured.containsKey(type.name())) return;
        // The class and its contiguous pointer variants have the actual HolyC
        // ABI stride. This is obtained from the guest rather than assumed.
        long base=address-type.depth()*(long)s.typeInfo.invokeExact(0L,16L);
        if((long)s.typeInfo.invokeExact(base,4L)!=0 || (long)s.typeInfo.invokeExact(base,5L)!=0)
            throw new SourceFailure("Persistent prompt records do not yet support class inheritance");
        if(s.records.size()+captured.size()>=64) throw new SourceFailure("Too many persistent prompt record types");
        long size=(long)s.typeInfo.invokeExact(base,3L);
        if(size<1 || size>65536) throw new SourceFailure("Invalid persistent record size");
        var fields=new ArrayList<Field>();
        captured.put(type.name(),new RecordType(type.name(),size,fields));
        for(long field=(long)s.typeInfo.invokeExact(base,6L);field!=0;field=(long)s.typeInfo.invokeExact(field,12L)) {
            long name=(long)s.typeInfo.invokeExact(field,7L);
            if(name==0 || fields.size()>=256 || (long)s.typeInfo.invokeExact(field,13L)!=0 ||
                    (long)s.typeInfo.invokeExact(field,14L)!=0)
                throw new SourceFailure("Unsupported persistent record member");
            long fieldType=(long)s.typeInfo.invokeExact(field,8L);
            var decoded=parameter(s,fieldType);
            recordType(s,decoded,fieldType,captured);
            long offset=(long)s.typeInfo.invokeExact(field,9L);
            long bytes=(long)s.typeInfo.invokeExact(field,10L);
            long count=(long)s.typeInfo.invokeExact(field,15L)!=0?(long)s.typeInfo.invokeExact(field,11L):0;
            if(offset<0 || bytes<0 || offset>size-bytes || count<0 || count>65536)
                throw new SourceFailure("Invalid persistent record member layout");
            fields.add(new Field(text(s,name),decoded,offset,bytes,count));
        }
        captured.put(type.name(),new RecordType(type.name(),size,List.copyOf(fields)));
    }

    private static long resolveType(Session s,Parameter type) throws Throwable {
        long name=type.name()==null?0:allocateString(s,type.name());
        try { return (long)s.typeResolve.invokeExact(s.cc,type.raw(),name,type.depth()); }
        finally { if(name!=0) DataHeap.free(name); }
    }

    private static void bindRecords(Session s) throws Throwable {
        var allocated=new LinkedHashMap<RecordType,Long>();
        for(var type:s.records.values()) {
            long name=allocateString(s,type.name());
            try {
                long handle=(long)s.recordNew.invokeExact(s.cc,name,type.size());
                if(handle!=0) allocated.put(type,handle);
            } finally {DataHeap.free(name);}
        }
        for(var item:allocated.entrySet()) for(var field:item.getKey().fields()) {
            long owner=item.getValue(), name=allocateString(s,field.name());
            try {s.recordMember.invokeExact(s.cc,owner,name,resolveType(s,field.type()),
                                            field.offset(),field.size(),field.count());}
            finally {DataHeap.free(name);}
        }
    }

    private static List<Definition> allFunctions(Session s) {
        var order=new ArrayList<>(s.platformFunctions.values());
        order.addAll(s.definitions.values());
        return order;
    }

    private static void bindDefinitions(Session s) throws Throwable {
        if(s.externalRecordNames.contains("CTask") && !s.platformFunctions.containsKey("Fs")) {
            long i64=(long)s.typeInfo.invokeExact(0L,19L), f64=(long)s.typeInfo.invokeExact(0L,18L);
            registerKernelContext(s);
            registerDesktop(s,i64,f64);
            for (var target : KernelExports.automatic(s.guest.getClassLoader(), s.platformFunctions.keySet()))
                registerExport(s,target);
        }
        bindRecords(s);
        var bind=method(s.guest,"PromptBindSymbol",void.class,5);
        long slot=1;
        for(var definition:allFunctions(s)) {
            var f=definition.prototype();
            var params=definition.parameters();
            long signature=DataHeap.calloc(Long.BYTES*(3L*params.size()+2L),0);
            if(signature==0) throw new OutOfMemoryError("HolyC prompt function signature");
            try {
                var layout=s.heap.allocation(signature);
                layout.setAtIndex(LONG,0,resolveType(s,definition.returnType()));
                for(int i=0;i<params.size();i++) {
                    layout.setAtIndex(LONG,3L*i+1,resolveType(s,params.get(i)));
                    Long defaultBits=definition.defaults().get(i);
                    if(defaultBits!=null) {
                        layout.setAtIndex(LONG,3L*i+2,1L);
                        layout.setAtIndex(LONG,3L*i+3,defaultBits);
                    }
                }
                layout.setAtIndex(LONG,3L*params.size()+1L,s.variadicTargets.containsKey(f.name())?1L:0L);
                boolean intrinsic=f.name().equals("ToBool") && s.platformFunctions.containsKey(f.name());
                bindSymbol(s,bind,f.name(),intrinsic?0:slot,f.argc(),signature);
                slot++;
            } finally {DataHeap.free(signature);}
        }
        if(!s.reportedExports && Boolean.getBoolean("hcrt.verifyExports")) {
            for(var e:s.platformFunctions.entrySet()) {
                var f=e.getValue();
                StringBuilder defaults=new StringBuilder();
                for(int i=0;i<f.parameters().size();i++) defaults.append(f.defaults().containsKey(i)?'1':'0');
                System.err.printf("hcrt-bound %s %s %s%n",e.getKey(),f.handle().type().descriptorString(),defaults);
            }
            s.reportedExports=true;
        }
        var allGlobals=new ArrayList<>(s.platformGlobals.values());
        allGlobals.addAll(s.globals.values());
        for(var global:allGlobals) {
            var shape=global.shape();
            long signature=DataHeap.calloc(Long.BYTES*(shape.size()+1L),0);
            if(signature==0) throw new OutOfMemoryError("HolyC global shape");
            try {
                var memory=s.heap.allocation(signature);
                memory.setAtIndex(LONG,0,resolveType(s,global.parameter()));
                for(int i=0;i<shape.size();i++) memory.setAtIndex(LONG,i+1,shape.get(i));
                bindSymbol(s,bind,global.name(),global.address(),-1-shape.size(),signature);
            } finally {DataHeap.free(signature);}
        }
    }

    public static long arrayExtent(long cc) throws Throwable {
        Session s=current();
        if(s.cc!=cc || s.pendingGlobal!=null)
            throw new IllegalStateException("Unexpected global array extent context");
        long count=(long)s.count.invokeExact(cc);
        if((long)s.valid.invokeExact(cc,count)==0) throw new IllegalStateException("Invalid global extent CIR");
        var extent=compileBody(s,"$PromptExtent",0,List.of(),List.of(),AirWordClass.Type.I64,count,0).handle();
        return (long)extent.invokeExact();
    }

    public static long allocateGlobal(long nameAddress,long width,long rank,long signature,long f64) throws Throwable {
        Session s=current();
        if(!s.continuous) throw new SourceFailure("Definitions require a continuous terminal");
        if(s.pendingGlobal!=null) throw new IllegalStateException("Another prompt global is being initialized");
        String name=text(s,nameAddress);
        if(s.platformFunctions.containsKey(name) || s.definitions.containsKey(name) || s.globals.containsKey(name))
            throw new SourceFailure("Prompt symbol already defined");
        if(s.globals.size()>=256) throw new SourceFailure("Too many globals in the terminal scope");
        if(rank<0 || rank>8) throw new SourceFailure("HolyC array rank exceeds eight dimensions");
        var layout=s.heap.allocation(signature);
        long type=layout.getAtIndex(LONG,0), extent=rank==0?0:1;
        var shape=new ArrayList<Long>();
        for(long i=1;i<=rank;i++) {
            long n=layout.getAtIndex(LONG,i);
            if(n<1 || n>65536 || extent>(1L<<24)/n)
                throw new SourceFailure("HolyC fixed array shape exceeds its dimension or element budget");
            shape.add(n);
            extent*=n;
        }
        var param=parameter(s,type);
        boolean record=param.name()!=null && param.depth()==0;
        if(width<1 || width>65536 || (!record && width!=1 && width!=2 && width!=4 && width!=8) ||
           width*Math.max(1,extent)>(64L<<20))
            throw new SourceFailure("HolyC global object exceeds its supported storage budget");
        var records=new LinkedHashMap<String,RecordType>();
        if(param.name()!=null) recordType(s,param,type,records);
        long address=DataHeap.calloc(width*Math.max(1,extent),s.durableHeap);
        if(address==0) throw new SourceFailure("HolyC global data exceeds the remaining guest heap");
        s.initializedElements=0;
        s.pendingGlobal=new Global(name,address,param,List.copyOf(shape),extent,width,
            f64!=0?AirWordClass.Type.F64:AirWordClass.Type.I64,records);
        return address;
    }

    public static void installGlobal(long cc,long initialized) throws Throwable {
        Session s=current();
        if(s.cc!=cc || s.pendingGlobal==null) throw new IllegalStateException("Missing prompt global initializer");
        var global=s.pendingGlobal;
        if(initialized!=0) {
            long element=initialized==1?0:initialized-2;
            if(element<0 || element>=Math.max(1,global.extent()) ||
               (initialized==1)!=(global.extent()==0))
                throw new IllegalStateException("Invalid managed initializer element");
            long count=(long)s.count.invokeExact(cc);
            if((long)s.valid.invokeExact(cc,count)==0) throw new IllegalStateException("Invalid global initializer CIR");
            var initializer=compileBody(s,"$PromptInitializer",0,List.of(),List.of(),global.type(),count,0).handle();
            long bits=global.type()==AirWordClass.Type.F64
                ? Double.doubleToRawLongBits((double)initializer.invokeExact())
                : (long)initializer.invokeExact();
            var memory=s.heap.allocation(global.address());
            long offset=global.width()*element;
            switch((int)global.width()) {
            case 1 -> memory.set(ValueLayout.JAVA_BYTE,offset,(byte)bits);
            case 2 -> memory.set(ValueLayout.JAVA_SHORT_UNALIGNED,offset,(short)bits);
            case 4 -> memory.set(ValueLayout.JAVA_INT_UNALIGNED,offset,(int)bits);
            case 8 -> memory.set(LONG,offset,bits);
            default -> throw new IllegalStateException("Unsupported managed initializer width");
            }
            if(initialized>1) {
                s.initializedElements=element+1;
                return;
            }
        } else if(s.initializedElements>0 && s.initializedElements<global.extent()) {
            // HolyC repeats the last specified value through the remainder,
            // unlike C's zero-fill rule. Copy the stored width and exact bits.
            var memory=s.heap.allocation(global.address());
            long width=global.width(), last=(s.initializedElements-1)*width;
            for(long i=s.initializedElements;i<global.extent();i++)
                MemorySegment.copy(memory,last,memory,i*width,width);
        }
        s.initializedElements=0;
        s.records.putAll(global.records());
        s.globals.put(global.name(),global);
        s.pendingGlobal=null;
    }

    /** Package prior declarations as existing typed AIR imports. This class
     * only defines the command or the new function, not copies of old bodies. */
    private static MethodHandle emit(Session s,AirWordClass.Function body,
                                     java.util.Collection<Definition> indirect) throws Throwable {
        var input=new ArrayList<AirWordClass.Function>();
        var imports=new ArrayList<Integer>();
        var handles=new ArrayList<MethodHandle>();
        for(var definition:allFunctions(s)) {
            imports.add(input.size());
            input.add(definition.prototype());
            handles.add(definition.handle());
        }
        for(var definition:indirect) {
            imports.add(input.size());
            input.add(definition.prototype());
            handles.add(definition.handle());
        }
        input.add(body);
        var generated=LoopHost.emit("LivePrompt"+NEXT.getAndIncrement(),input,imports,handles);
        var parameters=new Class<?>[body.argc()];
        for(int i=0;i<parameters.length;i++)
            parameters[i]=body.arguments().get(i)==AirWordClass.Type.F64 ? double.class : long.class;
        return java.lang.invoke.MethodHandles.publicLookup().findStatic(generated.type(),body.name(),
            java.lang.invoke.MethodType.methodType(body.result()==AirWordClass.Type.F64 ? double.class : long.class,parameters));
    }

    public static void installFunction(long cc,long nameAddress,long floatTail) throws Throwable {
        Session s=current();
        if(s.cc!=cc) throw new IllegalStateException("Definition from another compiler context");
        functionSlot(nameAddress);
        String name=text(s,nameAddress);
        var signature=method(s.guest,"LoopSignature",long.class,2);
        var variable=method(s.guest,"LoopVariable",long.class,2);
        int nargs=Math.toIntExact((long)signature.invokeExact(cc,0L));
        long nvars=(long)signature.invokeExact(cc,1L);
        if(nvars<nargs || nvars>64) throw new SourceFailure("Invalid prompt function locals");
        var locals=new ArrayList<Long>();
        var types=new ArrayList<AirWordClass.Type>();
        long floatTag=(long)signature.invokeExact(cc,3L);
        for(long i=0;i<nvars;i++) {
            long id=(long)variable.invokeExact(cc,i);
            locals.add(id);
            types.add((-id & 15)==floatTag ? AirWordClass.Type.F64 : AirWordClass.Type.I64);
        }
        var result=(long)signature.invokeExact(cc,2L)!=0 ? AirWordClass.Type.F64 : AirWordClass.Type.I64;
        long count=(long)s.count.invokeExact(cc);
        if((long)s.valid.invokeExact(cc,count)==0) throw new IllegalStateException("Invalid function CIR context");
        int frame=Math.toIntExact((long)signature.invokeExact(cc,4L));
        boolean voidReturn=(long)signature.invokeExact(cc,5L)!=0;
        if(floatTail!=0 && (!voidReturn || result!=AirWordClass.Type.I64))
            throw new IllegalStateException("Non-void function with a U0 fallthrough");
        var body=compileBody(s,name,nargs,locals,types,floatTail!=0?AirWordClass.Type.F64:result,count,frame);
        var handle=body.handle();
        if(floatTail!=0) {
            // The final expression executes once as a real double. Both the
            // direct import and the published code token still expose U0's
            // word carrier, including negative zero and NaN payload bits.
            var bits=MethodHandles.publicLookup().findStatic(Double.class,"doubleToRawLongBits",
                MethodType.methodType(long.class,double.class));
            handle=MethodHandles.filterReturnValue(handle,bits);
        }
        var prototype=new AirWordClass.Function(name,nargs,0,List.of(),List.of(),result,body.function().arguments(),List.of());
        long returnRaw=(long)s.typeInfo.invokeExact(0L,voidReturn?17L:result==AirWordClass.Type.F64?18L:19L);
        var parameters=new ArrayList<Parameter>();
        var newRecords=new LinkedHashMap<String,RecordType>();
        for(int i=0;i<nargs;i++) {
            long cls=(long)signature.invokeExact(cc,16L+i);
            var param=parameter(s,cls);
            if(param.depth()!=0) recordType(s,param,cls,newRecords);
            parameters.add(param);
        }
        // A KCAL slot is never the function's value. Give source code only
        // a real linker capability for this published, typed private method.
        long token=publishCode(s,prototype,handle);
        s.records.putAll(newRecords);
        s.definitions.put(name,new Definition(prototype,handle,new Parameter(returnRaw,null,0),
                          List.copyOf(parameters),Map.of(),token));
    }

    /** UserTaskCont still owns the queue insertion/removal and repeat decision.
     * The scalar compiler uses an independent guest heap for each context. */
    public static long newContext(long buffer,long flags,long filename) throws Throwable {
        Session s=current();
        if(s.cc!=0 || s.compilerScope!=null || buffer!=0 || filename!=0)
            throw new IllegalStateException("Unexpected prompt compiler context");
        s.compilerHeap=s.heap.registerHeap();
        s.sourceBytes=s.sourceTextBytes=s.sourceFiles=0;
        try {
            s.compilerScope=s.heap.enter(s.compilerHeap);
            s.cc=LoopHost.initialize(s.lexer,s.guest,s.heap,new byte[0]);
            // Bind private scalar tables before the original try body calls Lex.
            method(s.guest,"LoopBind",void.class,1).invokeExact(s.cc);
            s.externalRecordNames=Set.copyOf(KernelTypes.bind(s.guest,s.heap,s.cc).keySet());
            bindDefinitions(s);
            method(s.guest,"PromptConfigure",void.class,2).invokeExact(s.cc,flags);
            return s.cc;
        } catch(Throwable failure) {
            s.cc=0;
            retireCompiler(s);
            throw failure;
        }
    }

    public static void deleteContext(long cc) {
        Session s=current();
        if(s.cc!=cc || s.compilerScope==null)
            throw new IllegalStateException("Unexpected retired prompt compiler context");
        s.cc=0;
        retireCompiler(s);
    }

    private static void retireCompiler(Session s) {
        s.release();
        if(s.pendingGlobal!=null) {
            DataHeap.free(s.pendingGlobal.address());
            s.pendingGlobal=null;
        }
        s.sourceAttachments.clear();
        LoopHost.clearCompiler();
        try {
            if(s.compilerScope!=null) s.compilerScope.close();
        } finally {
            s.compilerScope=null;
            s.heap.retireHeap(s.compilerHeap);
            s.compilerHeap=0;
        }
    }

    /** A JVM exception region, replacing native setjmp/longjmp for this
     * UserTaskCont entry only. Nothing here parses, executes or reads commands. */
    public static long tryIteration(long cc) throws Throwable {
        Session s=current();
        long label=(long)s.answer.invokeExact(12L);
        var title=s.heap.allocationTail(label);
        byte[] saved=cString(s,label);
        long titleSource=(long)s.answer.invokeExact(13L);
        try {
            return (long)method(s.guest,"PromptTryBody",long.class,1).invokeExact(cc);
        } catch(SourceFailure | LoopHost.TokenBudget rejected) {
            method(s.guest,"PromptCompilerExcept",void.class,1).invokeExact(cc);
            s.diagnostic=rejected.getMessage();
            s.errors++;
            method(s.guest,"PromptCatch",void.class,0).invokeExact();
            if((long)s.answer.invokeExact(8L)==0) throw rejected; // native EndCatch contract
            return s.eof ? 0 : 1;
        } catch(GuestExceptions.Thrown rejected) {
            // Generated HolyC already populated Fs->except_ch. Keep the
            // original guest catch path, but do not label it a compiler error.
            s.diagnostic=rejected.getMessage();
            s.guestFailure=true;
            s.errors++;
            method(s.guest,"PromptCatch",void.class,0).invokeExact();
            if((long)s.answer.invokeExact(8L)==0) throw rejected;
            return s.eof ? 0 : 1;
        } finally {
            // Recover abandoned compiler/context allocations on both a guest
            // throw and any unexpected host failure, before leaving this task.
            if(s.cc==cc) {
                try {
                    method(s.guest,"QueRem",void.class,1).invokeExact(cc);
                    method(s.guest,"PromptRestoreTitle",void.class,1).invokeExact(titleSource);
                    MemorySegment.copy(MemorySegment.ofArray(saved),0,title,0,saved.length);
                } finally { deleteContext(cc); }
            }
        }
    }

    public static void putExcept(long catchIt) throws Throwable {
        Session s=current();
        if(s.diagnostic==null) throw new IllegalStateException("Unexpected prompt exception");
        output(s,(s.guestFailure ? "" : "Compiler: ")+s.diagnostic+"\n");
        s.diagnostic=null;
        s.guestFailure=false;
        method(s.guest,"PromptCatchExcept",void.class,1).invokeExact(catchIt);
    }

    public static long rejectDocUnlock(long doc) throws Throwable {
        if(current().terminal!=null) return current().terminal.unlock(doc);
        throw new UnsupportedOperationException("DolDoc terminal recovery is not bound");
    }

    public static void rejectStore(long cc,long b) {
        throw new UnsupportedOperationException("Native AOT not part of the prompt");
    }
    public static void rejectBuffer(long cc,long p,long n) { rejectStore(cc,n); }

    /** Replaces native COCCompile, taking the already-produced live HolyC CIR.
     * No text wrapping, reparsing, native compilation or constant folding here. */
    public static long compileStatement(long cc,long type) throws Throwable {
        Session s=current();
        if(s.cc!=cc || (!s.continuous && s.compiled!=0) || s.pending!=null)
            throw new IllegalArgumentException("Prompt supports exactly one executable statement");
        long count=(long)s.count.invokeExact(cc);
        if((long)s.valid.invokeExact(cc,count)==0)
            throw new IllegalArgumentException("Invalid prompt CIR context");
        long id=NEXT.getAndIncrement();
        String symbol="$PromptEntry"+id;
        var result=AirWordClass.Type.I64;
        long returnOpcode=(long)s.control.invokeExact(3L);
        Boolean floating=null;
        for(long i=1;i<=count;i++) if((long)s.node.invokeExact(cc,i,0L)==returnOpcode) {
            boolean wantFloat=(long)s.detail.invokeExact(cc,i,8L)!=0;
            if(floating!=null && floating!=wantFloat)
                throw new SourceFailure("Prompt return paths disagree on their result type");
            floating=wantFloat;
        }
        if(Boolean.TRUE.equals(floating)) result=AirWordClass.Type.F64;
        var entry=compileBody(s,symbol,0,List.of(),List.of(),result,count,0).handle();
        boolean f64=result==AirWordClass.Type.F64;
        s.pending=s.program.publish(new ProgramLinker.Definition("prompt.command."+id,
            Map.of(symbol,new ProgramLinker.Code(entry,f64?":D":":J")),Map.of()));
        s.token=s.pending.exportToken(symbol);
        long rawType=(long)s.answer.invokeExact(f64?10L:6L);
        s.heap.allocation(type).set(LONG,0,rawType);
        return s.token;
    }

    /** The typed managed call returns raw F64 bits for the guest Fs->answer word. */
    public static long invokeFloatStatement(long token) {
        Session s=current();
        if(s.token!=token || s.pending==null) throw new IllegalArgumentException("Unregistered prompt command");
        return s.program.invoke(token,new ProgramLinker.CallType(":D"));
    }

    public static void releaseStatement(long token) throws Throwable {
        Session s=current();
        if(s.token!=token || s.pending==null) throw new IllegalArgumentException("Unregistered prompt command");
        s.last=s.answer((long)s.answer.invokeExact(1L));
        s.compiled++;
        s.release();
    }

    /** Requires a live Fs allocation and entered Java platform I/O scope. */
    public static Result runPrompt(GuestEnvironment environment) throws Throwable {
        return run(environment,false,null).last();
    }

    /** Run the original HolyC UserTaskCont until terminal EOF. */
    public static SessionResult runSession(GuestEnvironment environment) throws Throwable {
        return run(environment,true,null);
    }

    /** The same UserTaskCont, with I/O connected to the active guest document. */
    public static SessionResult runSession(GuestEnvironment environment, GuestTerminal terminal) throws Throwable {
        return run(environment,true,java.util.Objects.requireNonNull(terminal));
    }

    private static SessionResult run(GuestEnvironment environment,boolean continuous,GuestTerminal terminal) throws Throwable {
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
                if(terminal!=null) terminal.registerStrings(strings);
                var session=new Session(data,guest,lexer,program,platform,bitmap,heap,continuous,terminal,environment.registry());
                if(ACTIVE.get()!=null) throw new IllegalStateException("Prompt context is already active");
                ACTIVE.set(session);
                try {
                    if(continuous) {
                        long initial=(long)session.answer.invokeExact(7L);
                        if(initial==0) throw new IllegalStateException("UserTaskCont requires its initialized task compiler queue");
                        method(guest,"UserTaskCont",void.class,0).invokeExact();
                        if(!session.eof || session.cc!=0 || session.pending!=null ||
                           session.pendingGlobal!=null || initial!=(long)session.answer.invokeExact(7L))
                            throw new IllegalStateException("UserTaskCont did not restore its runtime scopes");
                        return new SessionResult(session.compiled,session.errors,session.last,session.definitions.size()+session.globals.size());
                    }
                    session.cc=LoopHost.initialize(lexer,guest,data,new byte[0]);
                    method(guest,"LoopBind",void.class,1).invokeExact(session.cc);
                    bindDefinitions(session);
                    method(guest,"PromptStart",void.class,1).invokeExact(session.cc);
                    LoopHost.Lex(session.cc);
                    long result=(long)method(guest,"ExeCmdLine",long.class,1).invokeExact(session.cc);
                    if(session.compiled!=1 || session.pending!=null || session.reads<2)
                        throw new IllegalStateException("Expected one compiled and retired prompt command");
                    return new SessionResult(1,0,session.answer(result),0);
                } finally {
                    session.release();
                    if(session.compilerScope!=null) retireCompiler(session);
                    retireApplications(session);
                    for(var publication:session.code.reversed()) publication.close();
                    ACTIVE.remove();
                    LoopHost.clearCompiler();
                }
            } finally { data.retireHeap(heap); }
        }
    }
}
