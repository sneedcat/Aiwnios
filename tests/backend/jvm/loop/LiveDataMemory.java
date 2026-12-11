package aiwnios.runtime;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/** Checked bindings for memory operations issued by live-compiled code.
 * Only payloads in the calling guest's current heap context are eligible. */
public final class LiveDataMemory {
    private LiveDataMemory() {}
    private static MemorySegment range(long addr,long width) {
        var tail=DataHeap.currentOwner().allocationTail(addr);
        if(width<0 || tail==null || tail.byteSize()<width)
            throw new IndexOutOfBoundsException("Live HolyC access is outside a guest allocation");
        return tail;
    }
    // STK_MemCpy is memmove. Resolve *both* complete spans before mutating
    // either; MemorySegment.copy preserves the original overlapping bytes.
    public static long MemCpy(long dst,long src,long count) {
        if(count!=0) MemorySegment.copy(range(src,count),0,range(dst,count),0,count);
        return dst;
    }
    public static long MemCmp(long a,long b,long count) {
        if(count==0) return 0;
        var left=range(a,count).asSlice(0,count);
        var right=range(b,count).asSlice(0,count);
        long i=left.mismatch(right);
        if(i<0) return 0;
        // x64 HCRT returns the signed difference of unsigned bytes.
        return Byte.toUnsignedInt(left.get(ValueLayout.JAVA_BYTE,i))-
               Byte.toUnsignedInt(right.get(ValueLayout.JAVA_BYTE,i));
    }
    public static long MemSet(long dst,long value,long count) {
        if(count!=0) range(dst,count).asSlice(0,count).fill((byte)value);
        return dst;
    }
    private static long fillWords(long dst,long value,long count,int stride) {
        // Unlike MemSet, the HCRT word-fill loops take a signed element count.
        if(count<=0) return dst;
        long bytes=Math.multiplyExact(count,stride);
        var block=range(dst,bytes).asSlice(0,bytes);
        if(value==0) block.fill((byte)0);
        else for(long i=0;i<bytes;i+=stride) {
            switch(stride) {
            case 2 -> block.set(ValueLayout.JAVA_SHORT_UNALIGNED,i,(short)value);
            case 4 -> block.set(ValueLayout.JAVA_INT_UNALIGNED,i,(int)value);
            case 8 -> block.set(ValueLayout.JAVA_LONG_UNALIGNED,i,value);
            default -> throw new AssertionError("Invalid HolyC fill width");
            }
        }
        return dst;
    }
    public static long MemSetU16(long dst,long value,long count) {return fillWords(dst,value,count,2);}
    public static long MemSetU32(long dst,long value,long count) {return fillWords(dst,value,count,4);}
    public static long MemSetU64(long dst,long value,long count) {return fillWords(dst,value,count,8);}
    public static long enterFrame(int bytes) {
        if(bytes<1 || bytes>65536) throw new IllegalArgumentException("Invalid live guest frame extent");
        long address=DataHeap.calloc(bytes,0);
        if(address==0) throw new OutOfMemoryError("HolyC local frame");
        return address;
    }
    public static void leaveFrame(long address) { DataHeap.free(address); }
    public static double loadF64(long addr) {
        return range(addr,Double.BYTES).get(ValueLayout.JAVA_DOUBLE_UNALIGNED,0);
    }
    public static void storeF64(long addr,double value) {
        range(addr,Double.BYTES).set(ValueLayout.JAVA_DOUBLE_UNALIGNED,0,value);
    }
    public static long load(long addr,int mode) {
        return switch(mode) {
        case 1 -> Byte.toUnsignedLong(range(addr,1).get(ValueLayout.JAVA_BYTE,0));
        case 2 -> Short.toUnsignedLong(range(addr,2).get(ValueLayout.JAVA_SHORT_UNALIGNED,0));
        case 4 -> Integer.toUnsignedLong(range(addr,4).get(ValueLayout.JAVA_INT_UNALIGNED,0));
        case 8 -> range(addr,8).get(ValueLayout.JAVA_LONG_UNALIGNED,0);
        case 0x11 -> range(addr,1).get(ValueLayout.JAVA_BYTE,0);
        case 0x12 -> range(addr,2).get(ValueLayout.JAVA_SHORT_UNALIGNED,0);
        case 0x14 -> range(addr,4).get(ValueLayout.JAVA_INT_UNALIGNED,0);
        default -> throw new IllegalArgumentException("Unsupported HolyC load width");
        };
    }
    public static void store(long addr,long bits,int width) {
        switch(width) {
        case 1 -> range(addr,1).set(ValueLayout.JAVA_BYTE,0,(byte)bits);
        case 2 -> range(addr,2).set(ValueLayout.JAVA_SHORT_UNALIGNED,0,(short)bits);
        case 4 -> range(addr,4).set(ValueLayout.JAVA_INT_UNALIGNED,0,(int)bits);
        case 8 -> range(addr,8).set(ValueLayout.JAVA_LONG_UNALIGNED,0,bits);
        default -> throw new IllegalArgumentException("Unsupported HolyC store width");
        }
    }
}
