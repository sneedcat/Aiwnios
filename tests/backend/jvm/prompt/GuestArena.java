package aiwnios.runtime;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.TreeMap;

/** One address space per live prompt task. Pointer arithmetic and all guest
 * fields use FFM bounds on the same segment, not a proof per allocation.
 * Only allocation, release, stack and host service edges have extra checks. */
public final class GuestArena implements AutoCloseable {
    private static final ThreadLocal<GuestArena> CURRENT=new ThreadLocal<>();
    private final DataHeap owner;
    private final DataHeap.Linear region;
    private final MemorySegment bytes;
    private final long task,flags,breakBit;
    private final Set<Long> window;
    private record Literal(Class<?> owner, int index) {}
    private final HashMap<Literal,Long> literals=new HashMap<>();
    private int literalTop=512;
    private final ArrayDeque<Long> frames=new ArrayDeque<>();
    private final HashMap<Long,byte[]> inputs=new HashMap<>();
    private final TreeMap<Long,Long> blocks=new TreeMap<>();
    private long heap,stack;
    private int budget;
    private String creating;
    private static final int LOW=1024;

    GuestArena(DataHeap owner,long task) {
        this.owner=owner;
        this.task=task;
        window=Set.of("win_left","win_right","win_top","win_bottom","win_width","win_height",
            "pix_left","pix_top","scroll_x","scroll_y").stream()
            .map(name->task+KernelTypes.taskScalarOffset(name)).collect(Collectors.toUnmodifiableSet());
        flags=task+KernelTypes.taskFlagsOffset("task_flags");
        breakBit=KernelTypes.integerLiteral("TASKf_BREAK_LOCKED");
        region=owner.openLinear(8<<20);
        bytes=region.bytes;
        heap=region.base+LOW;
        stack=region.base+bytes.byteSize();
    }

    private static GuestArena active() {
        var g=CURRENT.get();
        if(g==null || g.owner!=DataHeap.currentOwner()) throw new IllegalStateException("Inactive guest region");
        if(--g.budget<0) throw new IllegalStateException("Guest memory operation budget exhausted");
        return g;
    }
    private long offset(long p) {
        if(!region.contains(p)) throw new IndexOutOfBoundsException("Address outside guest region");
        return p-region.base;
    }
    private void checkTask(long t) {
        if(t!=0 && t!=task) throw new IllegalArgumentException("Expected current task");
    }
    private void input(long p) {
        var bytes=PromptHost.desktopString(p);
        inputs.put(p,bytes);
    }
    Object call(MethodHandle body,KernelExports.Prototype fn,Object[] args) throws Throwable {
        if(CURRENT.get()!=null || owner!=DataHeap.currentOwner() || task!=air.runtime.TaskContext.load(0,0xf0))
            throw new PromptHost.SourceFailure("Foreign AOT entry");
        long old=heap, before=owner.load(flags,4);
        var saved=new TreeMap<>(blocks);
        var original=bytes.asSlice(0,heap-region.base).toArray(ValueLayout.JAVA_BYTE);
        try {
            for(int i=0;i<args.length;i++) {
                var t=fn.args().get(i);
                long value=(long)args[i];
                if(t.depth()==0 || value==0) continue;
                if(t.name().equals("CTask")) checkTask(value);
                else if(t.name().equals("U8i")) input(value);
                else if(!blocks.containsKey(value)) throw new IllegalArgumentException("Unknown guest record");
            }
            creating=fn.result().depth()==1 ? fn.result().name() : null;
            CURRENT.set(this);
            budget=1_000_000;
            Object result=body.invokeWithArguments(args);
            if(!frames.isEmpty()) throw new IllegalStateException("Unbalanced guest frames");
            if(creating!=null && (long)result!=0)
                bytes.asSlice(offset((long)result),KernelTypes.recordBytes(creating));
            return result;
        } catch(Throwable failure) {
            // A failed call must not leave the task's break lock set or
            // half-destroy a record that the next prompt command can repair.
            long mask=1L<<breakBit;
            owner.store(flags, (owner.load(flags,4)&~mask)|(before&mask),4);
            MemorySegment.copy(MemorySegment.ofArray(original),0,bytes,0,original.length);
            blocks.clear();
            blocks.putAll(saved);
            heap=old;
            if(failure instanceof RuntimeException)
                throw new PromptHost.SourceFailure("Bounded guest: "+failure.getMessage());
            throw failure;
        } finally {
            stack=region.base+bytes.byteSize();
            frames.clear();
            inputs.clear();
            literals.clear();
            literalTop=512;
            creating=null;
            CURRENT.remove();
        }
    }

    public static long load(int segment,long offset) {
        if(segment!=0 || offset!=0xf0) throw new IllegalArgumentException("Unknown task segment");
        return active().task;
    }
    public static long objectPart(long n,long task) {
        var g=active();
        g.checkTask(task);
        if(n<1 || n>g.stack-g.heap-32) throw new IllegalArgumentException("Guest arena exhausted");
        var p=g.heap;
        g.heap=(p+n+15)&~15L;
        g.bytes.asSlice(g.offset(p),g.heap-p).fill((byte)0);
        g.blocks.put(p,n);
        return p;
    }
    public static void free(long p) {
        if(p==0) return;
        var g=active();
        if(g.blocks.remove(p)==null) throw new IllegalArgumentException("Invalid guest free");
        var last=g.blocks.lastEntry();
        g.heap=last==null?g.region.base+LOW:(last.getKey()+last.getValue()+15)&~15L;
    }
    public static long allocateFrame(long n,long pad) {
        var g=active();
        if(n<0 || pad<0 || n>g.stack-g.heap-32 || pad>g.stack-g.heap-32-n)
            throw new IllegalArgumentException("Guest stack exhausted");
        long p=(g.stack-n-pad-16)&~15L;
        g.frames.push(g.stack);
        g.bytes.asSlice(g.offset(p),g.stack-p).fill((byte)0);
        g.stack=p;
        return p;
    }
    public static void freeFrame(long p) {
        var g=active();
        if(p!=g.stack || g.frames.isEmpty()) throw new IllegalStateException("Invalid guest frame");
        g.stack=g.frames.pop();
    }
    public static long blkdev() throws Throwable {
        var g=active();
        var accessor=MethodHandles.publicLookup().findStatic(Class.forName("aiwnios.runtime.HcrtTaskRuntime"),
            "blkdevSegment",MethodType.methodType(MemorySegment.class));
        var disk=(MemorySegment)accessor.invokeExact();
        long off=KernelTypes.memberOffset("CBlkDevGlbls","tmp_filename");
        long value=disk.get(ValueLayout.JAVA_LONG_UNALIGNED,off);
        // Mirror the string as a scoped input token, not a native pointer.
        if(off<0 || off>LOW-8) throw new IllegalStateException("Invalid runtime layout");
        long token=g.region.base+LOW-1;
        if(value!=0) g.inputs.put(token,PromptHost.desktopString(value));
        store64(g.region.base+off,value==0?0:token);
        return g.region.base;
    }
    public static long length(long p) {
        long n=0;
        while(loadU8(p+n)!=0) n++;
        return n;
    }
    public static void checkViewerPath(long name,long flags) {
        // This path is only a guest string for mask comparison. It is not
        // a capability for any host file operation.
        if(flags!=0 || length(name)>=256)
            throw new IllegalArgumentException("Invalid guest pathname");
    }
    public static long address(Class<?> owner,int index,String hex,int align) {
        var g=active();
        var key=new Literal(owner,index);
        var known=g.literals.get(key);
        if(known!=null) return known;
        if(index<0 || align<1 || align>16 || (align&(align-1))!=0 || hex.isEmpty() || hex.length()>1024)
            throw new IllegalArgumentException("Invalid guest literal");
        var data=HexFormat.of().parseHex(hex);
        int start=(g.literalTop+align-1)&-align;
        if(data.length>LOW-1-start) throw new IllegalArgumentException("Guest literal table full");
        MemorySegment.copy(MemorySegment.ofArray(data),0,g.bytes,start,data.length);
        g.literalTop=start+data.length;
        long p=g.region.base+start;
        g.literals.put(key,p);
        return p;
    }
    public static void DCDel(long dc) throws Throwable {
        if(dc!=0) throw new IllegalArgumentException("Guest does not own a graphics device");
        var release=MethodHandles.publicLookup().findStatic(Class.forName("HcrtCompiledGraphics"),
            "DCDel",MethodType.methodType(void.class,long.class));
        release.invokeExact(dc);
    }
    public static long stringCopy(long dst,long src) {
        var g=active();
        var input=g.inputs.get(src);
        if(input==null && g.region.contains(src)) return copy(dst,src,length(src)+1);
        if(input==null) throw new IllegalArgumentException("Unregistered string input");
        var block=g.blocks.floorEntry(dst);
        if(block==null || g.creating==null || dst-block.getKey()>block.getValue()-input.length ||
                KernelTypes.byteArrayCapacity(g.creating,dst-block.getKey())<input.length)
            throw new IllegalArgumentException("Input exceeds guest record field");
        MemorySegment.copy(MemorySegment.ofArray(input),0,g.bytes,g.offset(dst),input.length);
        return dst;
    }
    public static long copy(long dst,long src,long n) {
        var g=active();
        MemorySegment.copy(g.bytes,g.offset(src),g.bytes,g.offset(dst),n);
        return dst;
    }
    public static long load64(long p) {
        var g=active();
        if(!g.region.contains(p) && g.window.contains(p)) return g.owner.load(p,8);
        return g.bytes.get(ValueLayout.JAVA_LONG_UNALIGNED,g.offset(p));
    }
    public static long loadI32(long p) {var g=active();return g.bytes.get(ValueLayout.JAVA_INT_UNALIGNED,g.offset(p));}
    public static long loadU32(long p) {return loadI32(p)&0xffffffffL;}
    public static long loadI8(long p) {var g=active();return g.bytes.get(ValueLayout.JAVA_BYTE,g.offset(p));}
    public static long loadU8(long p) {return loadI8(p)&255L;}
    public static long loadI16(long p) {var g=active();return g.bytes.get(ValueLayout.JAVA_SHORT_UNALIGNED,g.offset(p));}
    public static long loadU16(long p) {return loadI16(p)&65535L;}
    public static double loadF64(long p) {return Double.longBitsToDouble(load64(p));}
    public static void store64(long p,long v) {var g=active();g.bytes.set(ValueLayout.JAVA_LONG_UNALIGNED,g.offset(p),v);}
    public static void store32(long p,long v) {var g=active();g.bytes.set(ValueLayout.JAVA_INT_UNALIGNED,g.offset(p),(int)v);}
    public static void store16(long p,long v) {var g=active();g.bytes.set(ValueLayout.JAVA_SHORT_UNALIGNED,g.offset(p),(short)v);}
    public static void store8(long p,long v) {var g=active();g.bytes.set(ValueLayout.JAVA_BYTE,g.offset(p),(byte)v);}
    public static void storeF64(long p,double v) {store64(p,Double.doubleToRawLongBits(v));}
    public static long bitOpFrame(long p,long bit,int mode,long frame,long n) {
        long selected=p+(bit>>3);
        boolean locked=(mode>>>1)!=0 && (mode&1)!=0;
        int width=locked?4:1;
        if(n<width || Long.compareUnsigned((locked?selected&~3L:selected)-frame,n-width)>0)
            throw new IndexOutOfBoundsException("Guest bit operation exceeds private frame");
        return bitOp(p,bit,mode);
    }
    public static long bitOp(long p,long bit,int mode) {
        var g=active();
        int op=mode>>>1;
        if(p==g.flags && bit==g.breakBit && op==1) {
            synchronized(g.owner) {
                long old=g.owner.load(p,4);
                g.owner.store(p,old|(1L<<bit),4);
                return old>>>bit&1L;
            }
        }
        long a=p+(bit>>3), old=loadU8(a), mask=1L<<(bit&7);
        switch(op) {
            case 0 -> { }
            case 1 -> store8(a,old|mask);
            case 2 -> store8(a,old&~mask);
            case 3 -> store8(a,old^mask);
            default -> throw new IllegalArgumentException("Invalid guest bit operation");
        }
        return (old&mask)==0?0:1;
    }
    public void close() {region.close();}
}
