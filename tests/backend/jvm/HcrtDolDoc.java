package aiwnios.runtime;

import air.runtime.ModuleBlobs;
import air.runtime.NativeCalls;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/** Bounded, plain DolDoc over the live Java task and virtual drive environment. */
public final class HcrtDolDoc implements AutoCloseable {
    private static final ThreadLocal<HcrtDolDoc> ACTIVE=new ThreadLocal<>();
    private static final ValueLayout.OfByte BYTE=ValueLayout.JAVA_BYTE;
    private final Arena arena=Arena.ofShared();
    private final Class<?> guest=Class.forName("HcrtCompiledDolDoc");
    private final DataHeap heap=DataHeap.currentOwner();
    private final MemorySegment state;
    private final MemorySegment[] bitmaps=new MemorySegment[7];
    private final long diskAddress;
    private final NativeCalls.Registration link;
    private long completedWrites;
    private long tokenCtrl;
    private AutoCloseable lexicalState;
    private final java.util.ArrayList<Long> tokenAllocations=new java.util.ArrayList<>();
    private ShellSession shell;

    private HcrtDolDoc(HcrtTaskRuntime task) throws Exception {
        diskAddress=task.blkdevSegment().address();
        try {
            var layout=guest.getMethod("JvmDocLayout",long.class);
            state=arena.allocate((long)layout.invoke(null,0L),8);
            for (int i=0;i<bitmaps.length;i++) bitmaps[i]=arena.allocate(16L*Integer.BYTES,8);
            var cb=MethodHandles.publicLookup().findStatic(guest,"EdLeftClickLink",
                MethodType.methodType(long.class,long.class,long.class));
            link=NativeCalls.registerManaged(cb,"JJ:J");
        } catch(Exception | Error error) {
            arena.close();
            throw error;
        }
    }

    private static HcrtDolDoc scope() {
        var doc=ACTIVE.get();
        if (doc==null || DataHeap.currentOwner()!=doc.heap) throw new IllegalStateException("DolDoc heap not bound");
        return doc;
    }

    static void verify(HcrtTaskRuntime task,HcrtCompilerStartup compiler,GuestEnvironment environment) throws Exception {
        Path directory=Files.createTempDirectory("aiwn-jvm-doldoc-").toAbsolutePath();
        try {
            var destination=directory.resolve("save.txt");
            Files.writeString(destination,"pre-existing data that is longer than the edited file\n".repeat(4));
            try (var mount=environment.io().mountTemporary('J',directory,true);
                 var doc=new HcrtDolDoc(task); var strings=task.stringScope().registerModule(doc.guest);
                 var blobs=compiler.registerModuleBlobs(doc.guest)) {
                if (ACTIVE.get()!=null) throw new IllegalStateException("Nested plain DolDoc probe");
                ACTIVE.set(doc);
                try {
                    doc.initialize();
                    byte[] edited=doc.edit(destination,"(EDIT)","(EDIT)");
                    System.out.printf("boot-doldoc-write %d %s%n",edited.length,digest(edited));
                    edited=doc.edit(destination,"xz\b","x");
                    System.out.printf("boot-doldoc-key %d %s%n",edited.length,digest(edited));
                    long a=doc.allocate("A"), b=doc.allocate("B\tC\n");
                    try {
                        long style=(long)doc.guest.getMethod("JvmDocStyleGeometry",long.class,long.class).invoke(null,a,b);
                        if(style==0) throw new AssertionError("Guest styled layout failed");
                        System.out.printf("boot-doldoc-style %016X%n",style);
                    } finally {free(b); free(a);}
                } finally { ACTIVE.remove(); }
            }
        } finally {
            try (var files=Files.list(directory)) {
                for (Path child : files.toList()) Files.delete(child);
            }
            Files.delete(directory);
        }
    }

    static void verifyWelcome(HcrtTaskRuntime task,HcrtCompilerStartup compiler,GuestEnvironment environment) throws Exception {
        try(var session=new EditorSession(task,compiler,environment,true);
            var active=session.enter()) {
            try {session.attach();}
            finally {session.detach();}
        }
    }

    private void initialize() throws Exception {
        guest.getMethod("JvmDocBitmaps").invoke(null);
        guest.getMethod("JvmDocDefaults").invoke(null);
    }

    private static String digest(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private byte[] edit(Path output,String keys,String inserted) throws Exception {
        long name=allocate("J:/save.txt"), a=allocate("alpha $$ literal\nbeta\tsecond\n"), b=allocate(keys);
        try {
            var exercise=guest.getMethod("JvmDocExercise",long.class,long.class,long.class);
            if ((long)exercise.invoke(null,name,a,b)!=1) throw new AssertionError("Original DocWrite did not write");
            byte[] written=Files.readAllBytes(output);
            byte[] expected=("al"+inserted+"pha $$ literal\nbeta\tsecond\n").getBytes(StandardCharsets.US_ASCII);
            if (!Arrays.equals(written,expected)) throw new AssertionError("DocWrite disagreed with the inserted text: "+
                new String(written,StandardCharsets.US_ASCII));
            return written;
        } finally { free(b); free(a); free(name); }
    }

    private long allocate(String s) {
        long address=DataHeap.calloc(s.length()+1L,0);
        if (address==0) throw new OutOfMemoryError("DolDoc test string");
        heap.allocation(address).setString(0,s);
        return address;
    }

    /** An actual guest plaintext editor bound to the scheduled foreground task. */
    static final class EditorSession implements AutoCloseable {
        private final Path directory=Files.createTempDirectory("aiwn-jvm-editor-");
        private final java.util.ArrayDeque<AutoCloseable> scopes=new java.util.ArrayDeque<>();
        private final HcrtDolDoc host;
        private long document;
        private boolean saved;
        private final boolean welcome;

        EditorSession(HcrtTaskRuntime task,HcrtCompilerStartup compiler,GuestEnvironment environment,
                      boolean welcome) throws Exception {
            this.welcome=welcome;
            try {
                if(welcome) {
                    Files.createDirectory(directory.resolve("Doc"));
                    try(var input=HcrtDolDoc.class.getResourceAsStream("/boot/Start.DD")) {
                        if(input==null) throw new IllegalStateException("Boot image is missing the original Start.DD");
                        Files.copy(input,directory.resolve("Doc/Start.DD"));
                    }
                    scopes.push(environment.io().mountTemporary('R',directory,false));
                } else scopes.push(environment.io().mountTemporary('J',directory,true));
                host=new HcrtDolDoc(task);
                scopes.push(host);
                scopes.push(task.stringScope().registerModule(host.guest));
                scopes.push(compiler.registerModuleBlobs(host.guest));
                if(!welcome) Files.writeString(directory.resolve("save.txt"),"old longer content\n".repeat(12));
            } catch (Exception | Error failure) {
                try { close(); } catch(Exception cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        AutoCloseable enter() {
            if (ACTIVE.get()!=null) throw new IllegalStateException("Editor scope is already active");
            var strings=GuestStrings.enter(host.heap);
            var documentStrings=strings.registerModule(host.guest);
            ACTIVE.set(host);
            return () -> {
                if (ACTIVE.get()!=host) throw new IllegalStateException("Mismatched editor scope");
                try {documentStrings.close();} finally {
                    try {strings.close();} finally {ACTIVE.remove();}
                }
            };
        }

        boolean attached() {return document!=0;}

        void attach() throws Exception {
            host.initialize();
            if(welcome) {
                host.guest.getMethod("JvmDocMarkupTables").invoke(null);
                long path=host.allocate("R:/Doc/Start.DD");
                try {
                    document=(long)host.guest.getMethod("JvmDocReadWelcome",long.class).invoke(null,path);
                    long decoded=(long)host.guest.getMethod("JvmDocVerifyRead",long.class).invoke(null,document);
                    if (decoded==0 || decoded>>>32!=3) throw new AssertionError("Original Start.DD did not parse with three links: "+decoded);
                    long hash=(long)host.guest.getMethod("JvmDocWelcomeHash",long.class).invoke(null,document);
                    System.out.printf("boot-doldoc-open %d %d %016X%n",decoded&0xffffffffL,decoded>>>32,hash);
                } finally {free(path);}
                return;
            }
            long name=host.allocate("J:/save.txt"), sample=host.allocate("alpha $$ literal\nbeta\tsecond\n");
            try {
                document=(long)host.guest.getMethod("JvmDocAttach",long.class,long.class).invoke(null,name,sample);
                if (document==0) throw new IllegalStateException("Editor needs an unused guest document slot");
            } finally {free(sample); free(name);}
        }

        void paint(long task) throws Exception {
            if(document!=0) host.guest.getMethod("JvmDocPaint",long.class,long.class).invoke(null,task,document);
        }

        boolean owns(long address) {return address!=0 && address==document;}

        long recalc(long address,long flags) throws Exception {
            if(!owns(address)) throw new IllegalStateException("Unknown visible DolDoc");
            return (long)host.guest.getMethod("DocRecalc",long.class,long.class).invoke(null,address,flags);
        }

        void deliver(long code,long key,long scan) throws Exception {
            if (document==0 || welcome) return;
            long old=host.completedWrites;
            host.guest.getMethod("JvmDocMessage",long.class,long.class,long.class,long.class)
                .invoke(null,code,key,scan,document);
            if (host.completedWrites!=old) saved=true;
        }

        void detach() throws Exception {
            if (document!=0) {
                host.guest.getMethod("JvmDocDetach",long.class).invoke(null,document);
                document=0;
            }
            if(welcome) {
                if(host.tokenCtrl!=0) closeLex(host.tokenCtrl);
                host.guest.getMethod("JvmDocFreeMarkupTables").invoke(null);
            }
        }

        @Override public void close() throws Exception {
            Exception failure=null;
            while (!scopes.isEmpty()) try { scopes.pop().close(); }
            catch(Exception cleanup) {
                if (failure==null) failure=cleanup; else failure.addSuppressed(cleanup);
            }
            try {
                Path output=directory.resolve("save.txt");
                if(saved) {
                    byte[] data=Files.readAllBytes(output);
                    System.out.printf("boot-doldoc-desktop-saved %d %s%n",data.length,
                          digest(data));
                }
                Files.deleteIfExists(output);
                if(welcome) {
                    Files.deleteIfExists(directory.resolve("Doc/Start.DD"));
                    Files.deleteIfExists(directory.resolve("Doc"));
                }
                Files.deleteIfExists(directory);
            } catch(Exception cleanup) {
                if (failure==null) failure=cleanup; else failure.addSuppressed(cleanup);
            }
            if(failure!=null) throw failure;
        }
    }

    public static long newLex(long source,long flags,long filename) throws Throwable {
        var doc=scope();
        if (doc.tokenCtrl!=0 || filename!=0) throw new IllegalStateException("Nested or file-backed markup lexer");
        byte[] text=doc.cString(source);
        if (text.length>4096) throw new IllegalArgumentException("DolDoc command is too long");
        try {
            doc.lexicalState=HolyCLexHost.suspend();
            doc.tokenCtrl=HolyCLexHost.prepare(Class.forName("HolyCLex"),doc.heap,text,doc.tokenAllocations);
            return doc.tokenCtrl;
        } catch(Throwable failure) {
            try { doc.freeLexer(); } catch(Exception cleanup) {failure.addSuppressed(cleanup);}
            throw failure;
        }
    }

    public static long lex(long cc) throws Throwable {
        if (cc==0 || scope().tokenCtrl!=cc) throw new IllegalStateException("Unowned DolDoc lexer state");
        return HolyCLexHost.Lex(cc);
    }

    public static long literal(long cc) throws Exception {
        var doc=scope();
        return (long)doc.guest.getMethod("JvmDocLiteral",long.class).invoke(null,cc);
    }

    public static void closeLex(long cc) throws Exception {
        var doc=scope();
        if (cc==0 || doc.tokenCtrl!=cc) throw new IllegalStateException("Unowned DolDoc lexer state");
        try {doc.guest.getMethod("JvmDocReleaseLex",long.class).invoke(null,cc);}
        finally {doc.freeLexer();}
    }

    private void freeLexer() throws Exception {
        try {
            for(int i=tokenAllocations.size()-1;i>=0;i--) free(tokenAllocations.get(i));
        } finally {
            tokenAllocations.clear();
            tokenCtrl=0;
            if(lexicalState!=null) {
                try {lexicalState.close();} finally {lexicalState=null;}
            }
        }
    }

    public static long firstBit(long value) {return value!=0?Long.numberOfTrailingZeros(value):-1;}
    public static long readonlyPath(long path,long flags) {
        var doc=scope();
        String name=new String(doc.cString(path),StandardCharsets.US_ASCII);
        if (!name.equals("R:/Doc/Start.DD") || flags!=0) throw new IllegalArgumentException("Unexpected DolDoc media path");
        return doc.allocate(name);
    }
    public static long readMarkup(long path,long length,long attributes) {
        var tail=scope().heap.allocationTail(attributes);
        if (tail==null || tail.byteSize()<Long.BYTES) throw new IllegalStateException("Unowned DolDoc attributes");
        tail.set(ValueLayout.JAVA_LONG_UNALIGNED,0,0L);
        return GuestHostIO.read(path,length);
    }
    public static long noHighlight(long name,long mask,long flags) {
        byte[] path=scope().cString(name);
        String s=new String(path,StandardCharsets.US_ASCII);
        if(s.equals("R:/Doc/Start.DD") && flags==0) return 0;
        throw unsupported();
    }
    public static void checkNoBinary(long doc) throws Exception {
        scope().guest.getMethod("JvmDocAssertNoBins",long.class).invoke(null,doc);
    }

    /** Terminal input/echo/result all flow through the same guest DolDoc. */
    static final class ShellSession implements GuestTerminal,AutoCloseable {
        private final HcrtDolDoc host;
        private final java.util.function.BooleanSupplier open;
        private final MemorySegment newline;
        private long document;

        ShellSession(HcrtTaskRuntime task,java.util.function.BooleanSupplier open) throws Exception {
            this.open=open;
            host=new HcrtDolDoc(task);
            host.shell=this;
            newline=host.arena.allocateFrom("\n");
        }

        AutoCloseable enter() {
            HcrtDolDoc previous=ACTIVE.get();
            ACTIVE.set(host);
            return () -> {
                if(ACTIVE.get()!=host) throw new IllegalStateException("Mismatched shell DolDoc scope");
                if(previous==null) ACTIVE.remove();
                else ACTIVE.set(previous);
            };
        }

        @Override public void registerStrings(GuestStrings strings) {strings.registerModule(host.guest);}

        void attach() throws Exception {
            host.initialize();
            document=(long)host.guest.getMethod("JvmDocShellAttach").invoke(null);
            if(document==0) throw new IllegalStateException("Shell requires a guest task with no document");
        }

        void detach() throws Exception {
            if(document!=0) {
                try { host.guest.getMethod("JvmDocShellDetach",long.class).invoke(null,document); }
                finally { document=0; }
            }
        }

        boolean attached() {return document!=0;}

        void paint(long task) throws Exception {
            if(document==0) return;
            try(var scope=enter()) {
                host.guest.getMethod("JvmDocPaint",long.class,long.class).invoke(null,task,document);
            }
        }

        boolean owns(long address) {return address!=0 && address==document;}

        long recalc(long address,long flags) throws Exception {
            if(!owns(address)) throw new IllegalStateException("Unknown visible shell DolDoc");
            try(var scope=enter()) {
                return (long)host.guest.getMethod("DocRecalc",long.class,long.class).invoke(null,address,flags);
            }
        }

        @Override public long read(long message,long fallback,long flags) throws Exception {
            if(message!=0 || fallback!=0)
                throw new IllegalArgumentException("Expected the original CmdLinePmt input request");
            return (long)host.guest.getMethod("JvmDocShellRead",long.class,long.class).invoke(null,document,flags);
        }

        @Override public void write(long string) throws Exception {
            host.guest.getMethod("JvmDocShellPutS",long.class,long.class).invoke(null,document,string);
        }

        @Override public long unlock(long doc) throws Exception {
            if(doc!=document) throw new IllegalArgumentException("Unowned prompt document");
            return (long)host.guest.getMethod("DocUnlock",long.class).invoke(null,doc);
        }

        void reportProof() throws Exception {
            if(!Boolean.getBoolean("hcrt.graphicsShellVerify")) return;
            var line=host.guest.getMethod("JvmDocShellLine",long.class,long.class);
            var contents=new StringBuilder();
            for(long i=0;i<32;i++) {
                long address=(long)line.invoke(null,document,i);
                if(address==0) break;
                try {contents.append(new String(host.cString(address),StandardCharsets.UTF_8)).append('\n');}
                finally {free(address);}
            }
            System.out.println("boot-guest-shell-doc "+java.util.Base64.getEncoder()
                .encodeToString(contents.toString().getBytes(StandardCharsets.UTF_8)));
        }

        @Override public void close() {host.close();}
    }

    public static long shellOpen() {
        var shell=scope().shell;
        return shell!=null && shell.open.getAsBoolean()?1:0;
    }

    public static long shellNewline() {
        var shell=scope().shell;
        if(shell==null) throw new IllegalStateException("No bound shell newline buffer");
        return shell.newline.address();
    }

    private byte[] cString(long address) {
        byte[] source=ModuleBlobs.readCString(guest,address);
        if (source!=null) return source;
        var ptr=heap.allocationTail(address);
        if (ptr!=null)
            for(long i=0;i<ptr.byteSize();i++) if(ptr.get(BYTE,i)==0)
                return ptr.asSlice(0,i).toArray(BYTE);
        throw new IndexOutOfBoundsException("Invalid guest DolDoc string");
    }

    public static long docState() {return scope().state.address();}
    public static long graphics() {return HcrtGraphics.graphics();}
    public static long winmgr() {return HcrtGraphics.winmgr();}
    public static long counts() {return HcrtGraphics.counts();}
    public static long text() {return HcrtTaskRuntime.text();}
    public static long blkdev() {return scope().diskAddress;}
    public static long leftClick() {return scope().link.handle();}
    public static long bitmap0() {return scope().bitmaps[0].address();}
    public static long bitmap1() {return scope().bitmaps[1].address();}
    public static long bitmap2() {return scope().bitmaps[2].address();}
    public static long bitmap3() {return scope().bitmaps[3].address();}
    public static long bitmap4() {return scope().bitmaps[4].address();}
    public static long bitmap5() {return scope().bitmaps[5].address();}
    public static long bitmap6() {return scope().bitmaps[6].address();}
    public static long allocSize(long pointer) {return scope().heap.allocation(pointer).byteSize();}
    public static long upper(long ch) {return ch>='a' && ch<='z' ? ch-'a'+'A' : ch;}
    public static double seconds() {return HcrtGraphics.seconds();}
    public static long isCmdLineMode() {return 0;}
    public static void free(long pointer) {if (pointer!=0) DataHeap.free(pointer);}
    public static long length(long a) {return scope().cString(a).length;}
    public static long compare(long a,long b) {
        return Arrays.compareUnsigned(scope().cString(a),scope().cString(b));
    }
    public static long copy(long dst,long src,long size) {
        if (size==0) return dst;
        var state=scope();
        var target=state.heap.allocationTail(dst).asSlice(0,size);
        var source=state.heap.allocationTail(src);
        if(source==null && state.shell!=null && src==state.shell.newline.address()) source=state.shell.newline;
        if (source!=null) MemorySegment.copy(source,0,target,0,size);
        else {
            var bytes=ModuleBlobs.readBytes(state.guest,src,Math.toIntExact(size));
            if (bytes==null) throw new IndexOutOfBoundsException("Unowned DolDoc copy source");
            MemorySegment.copy(MemorySegment.ofArray(bytes),0,target,0,size);
        }
        return dst;
    }
    public static long stringCopy(long dst,long src) {
        var state=scope();
        var content=state.cString(src);
        var target=state.heap.allocationTail(dst).asSlice(0,content.length+1L);
        MemorySegment.copy(MemorySegment.ofArray(content),0,target,0,content.length);
        target.set(BYTE,content.length,(byte)0);
        return dst;
    }
    public static long cloneAllocation(long pointer,long task) {
        var mem=scope().heap.allocation(pointer);
        long result=DataHeap.malloc(mem.byteSize(),task);
        if (result==0) throw new OutOfMemoryError("DolDoc clone");
        return copy(result,pointer,mem.byteSize());
    }
    public static long occurrences(long pointer,long key) {
        long count=0;
        for(byte b:scope().cString(pointer)) if(Byte.toUnsignedInt(b)==key) count++;
        return count;
    }
    public static long write(long path,long data,long size,long date,long attr) {
        if (date!=0 || attr!=0) throw unsupported();
        long result=GuestHostIO.replaceFile(path,data,size);
        if (result!=0) scope().completedWrites++;
        return result;
    }
    private static UnsupportedOperationException unsupported() {
        return new UnsupportedOperationException("Plain DolDoc checkpoint does not support this rich editor operation");
    }
    public static long unsupportedLink(long a,long b) {throw unsupported();}
    public static long unsupported0J() {throw unsupported();}
    public static void unsupported0V() {throw unsupported();}
    public static long unsupported1J(long a) {throw unsupported();}
    public static void unsupported1V(long a) {throw unsupported();}
    public static long unsupported2J(long a,long b) {throw unsupported();}
    public static void unsupported2V(long a,long b) {throw unsupported();}
    public static long unsupported3J(long a,long b,long c) {throw unsupported();}
    public static void unsupported3V(long a,long b,long c) {throw unsupported();}
    public static long unsupported4J(long a,long b,long c,long d) {throw unsupported();}
    public static long unsupported5J(long a,long b,long c,long d,long e) {throw unsupported();}
    public static void unsupported6V(long a,long b,long c,long d,long e,long f) {throw unsupported();}
    public static long unsupportedJD(long a,double b) {throw unsupported();}
    @Override public void close() {
        try {link.close();} finally {arena.close();}
    }
}
