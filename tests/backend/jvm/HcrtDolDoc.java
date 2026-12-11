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
    private final Arena arena=Arena.ofConfined();
    private final Class<?> guest=Class.forName("HcrtCompiledDolDoc");
    private final DataHeap heap=DataHeap.currentOwner();
    private final MemorySegment state;
    private final MemorySegment[] bitmaps=new MemorySegment[6];
    private final long diskAddress;
    private final NativeCalls.Registration link;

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
                    byte[] edited=doc.edit(destination);
                    System.out.printf("boot-doldoc-write %d %s%n",edited.length,
                                      HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(edited)));
                } finally { ACTIVE.remove(); }
            }
        } finally {
            try (var files=Files.list(directory)) {
                for (Path child : files.toList()) Files.delete(child);
            }
            Files.delete(directory);
        }
    }

    private byte[] edit(Path output) throws Exception {
        guest.getMethod("JvmDocBitmaps").invoke(null);
        guest.getMethod("JvmDocDefaults").invoke(null);
        long name=allocate("J:/save.txt"), a=allocate("alpha $$ literal\nbeta\tsecond\n"), b=allocate("(EDIT)");
        try {
            var exercise=guest.getMethod("JvmDocExercise",long.class,long.class,long.class);
            if ((long)exercise.invoke(null,name,a,b)!=1) throw new AssertionError("Original DocWrite did not write");
            byte[] written=Files.readAllBytes(output);
            byte[] expected="al(EDIT)pha $$ literal\nbeta\tsecond\n".getBytes(StandardCharsets.US_ASCII);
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
        return GuestHostIO.replaceFile(path,data,size);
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
