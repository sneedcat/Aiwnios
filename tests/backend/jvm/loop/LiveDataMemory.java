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
    private static MemorySegment scalarRange(long addr,int width) {
        var owner=DataHeap.currentOwner();
        var span=owner.allocationTail(addr);
        if(span==null) span=owner.scalarTail(addr);
        if(span==null || span.byteSize()<width)
            throw new IndexOutOfBoundsException("Live HolyC store is outside writable guest storage");
        return span;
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
    // A bit index is signed relative to a byte pointer, not masked to
    // a machine word. Both ends must belong to the same live allocation.
    // The heap monitor serializes the byte update with free and other
    // bit operations even when two guest activities share an owner.
    private enum BitOperation { TEST, SET, RESET, COMPLEMENT }
    private static long bit(long base,long index,BitOperation operation) {
        synchronized(DataHeap.currentOwner()) {
            long delta=index>>3;
            var bytes=range(base,1);
            if(delta<0) {
                var earlier=range(Math.addExact(base,delta),1);
                if(earlier.byteSize()+delta!=bytes.byteSize())
                    throw new IndexOutOfBoundsException("Bit index outside guest allocation");
                bytes=earlier;
                delta=0;
            }
            int mask=1<<((int)index&7);
            int old=Byte.toUnsignedInt(bytes.get(ValueLayout.JAVA_BYTE,delta));
            int next=switch(operation) {
            case TEST -> old;
            case SET -> old|mask;
            case RESET -> old&~mask;
            case COMPLEMENT -> old^mask;
            };
            if(next!=old) bytes.set(ValueLayout.JAVA_BYTE,delta,(byte)next);
            return (old&mask)==0?0:1;
        }
    }
    public static long Bt(long base,long index) {return bit(base,index,BitOperation.TEST);}
    public static long Bts(long base,long index) {return bit(base,index,BitOperation.SET);}
    public static long Btr(long base,long index) {return bit(base,index,BitOperation.RESET);}
    public static long Btc(long base,long index) {return bit(base,index,BitOperation.COMPLEMENT);}
    public static long LBEqu(long base,long index,long value) {
        return bit(base,index,value==0?BitOperation.RESET:BitOperation.SET);
    }

    // CQue stores { next, last }. Never pass unchecked, mutable embedded
    // links to a native-memory method. Resolve every affected node before
    // the first write, then operate on those same checked segments.
    private static final ValueLayout.OfLong LINK=ValueLayout.JAVA_LONG_UNALIGNED;
    private static MemorySegment queue(long address) {
        return range(address,2*Long.BYTES).asSlice(0,2*Long.BYTES);
    }
    public static void QueInit(long head) {
        var node=queue(head);
        node.set(LINK,0,head);
        node.set(LINK,Long.BYTES,head);
    }
    public static void QueIns(long entry,long predecessor) {
        var node=queue(entry);
        var before=queue(predecessor);
        long successor=before.get(LINK,0);
        var after=queue(successor);
        node.set(LINK,Long.BYTES,predecessor);
        node.set(LINK,0,successor);
        before.set(LINK,0,entry);
        after.set(LINK,Long.BYTES,entry);
    }
    public static void QueInsRev(long entry,long successor) {
        QueIns(entry,queue(successor).get(LINK,Long.BYTES));
    }
    public static void QueRem(long entry) {
        var node=queue(entry);
        long successor=node.get(LINK,0), predecessor=node.get(LINK,Long.BYTES);
        var before=queue(predecessor);
        var after=queue(successor);
        before.set(LINK,0,successor);
        after.set(LINK,Long.BYTES,predecessor);
    }
    private static long measureQueue(long head,boolean bytes) {
        var sentinel=queue(head);
        long previous=head, total=0;
        for(long address=sentinel.get(LINK,0);address!=head;) {
            var node=queue(address);
            // A cycle not containing the sentinel must repeat a node with a
            // different predecessor. Reject it instead of looping forever.
            if(node.get(LINK,Long.BYTES)!=previous)
                throw new IllegalArgumentException("Invalid HolyC queue links");
            total+=bytes?DataHeap.msize(address):1;
            previous=address;
            address=node.get(LINK,0);
        }
        if(sentinel.get(LINK,Long.BYTES)!=previous)
            throw new IllegalArgumentException("Invalid HolyC queue tail");
        return total;
    }
    public static long QueCnt(long head) {return measureQueue(head,false);}
    public static long QueSize(long head) {return measureQueue(head,true);}

    public static long enterFrame(int bytes) {
        if(bytes<1 || bytes>65536) throw new IllegalArgumentException("Invalid live guest frame extent");
        long address=DataHeap.enterFrame(bytes);
        if(address==0) throw new OutOfMemoryError("HolyC local frame");
        return address;
    }
    public static void leaveFrame(long address) { DataHeap.leaveFrame(address); }
    public static double loadF64(long addr) {
        return Double.longBitsToDouble(load(addr,8));
    }
    public static void storeF64(long addr,double value) {
        scalarRange(addr,Double.BYTES).set(ValueLayout.JAVA_DOUBLE_UNALIGNED,0,value);
    }
    public static long load(long addr,int mode) {
        var owner=DataHeap.currentOwner();
        var tail=owner.allocationTail(addr);
        if(tail==null) tail=owner.scalarTail(addr);
        if(tail==null) return owner.readStatic(addr,mode);
        return switch(mode) {
        case 1 -> Byte.toUnsignedLong(tail.get(ValueLayout.JAVA_BYTE,0));
        case 2 -> Short.toUnsignedLong(tail.get(ValueLayout.JAVA_SHORT_UNALIGNED,0));
        case 4 -> Integer.toUnsignedLong(tail.get(ValueLayout.JAVA_INT_UNALIGNED,0));
        case 8 -> tail.get(ValueLayout.JAVA_LONG_UNALIGNED,0);
        case 0x11 -> tail.get(ValueLayout.JAVA_BYTE,0);
        case 0x12 -> tail.get(ValueLayout.JAVA_SHORT_UNALIGNED,0);
        case 0x14 -> tail.get(ValueLayout.JAVA_INT_UNALIGNED,0);
        default -> throw new IllegalArgumentException("Unsupported HolyC load width");
        };
    }
    public static void store(long addr,long bits,int width) {
        switch(width) {
        case 1 -> scalarRange(addr,1).set(ValueLayout.JAVA_BYTE,0,(byte)bits);
        case 2 -> scalarRange(addr,2).set(ValueLayout.JAVA_SHORT_UNALIGNED,0,(short)bits);
        case 4 -> scalarRange(addr,4).set(ValueLayout.JAVA_INT_UNALIGNED,0,(int)bits);
        case 8 -> scalarRange(addr,8).set(ValueLayout.JAVA_LONG_UNALIGNED,0,bits);
        default -> throw new IllegalArgumentException("Unsupported HolyC store width");
        }
    }
}
