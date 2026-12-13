package aiwnios.runtime;

import java.lang.foreign.ValueLayout;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.TreeMap;

/** Checked bindings for memory operations issued by live-compiled code.
 * Only payloads in the calling guest's current heap context are eligible. */
public final class LiveDataMemory {
    private LiveDataMemory() {}
    private static DataHeap.View range(long addr,long width) {
        var tail=DataHeap.currentOwner().viewTail(addr);
        if(width<0 || tail==null || tail.byteSize()<width)
            throw new IndexOutOfBoundsException("Live HolyC access is outside a guest allocation");
        return tail;
    }
    /** Memory ABI of --checked-memory AIR modules. Only the adapter may open
     * an invocation. A checked class outside this scope cannot dereference a
     * word. Each access uses a retained allocation identity, not a new lookup
     * by numeric address; Free + reuse of the same slot invalidates the view.
     * Pure direct calls in the closure inherit the same bounds. */
    public static final class Checked {
        private Checked() {}
        /** Record edges come from validated kernel-types.tsv, not from
         * guest-provided values. Recursive shapes are wired before publish. */
        static final class Shape {
            final long width;
            final HashMap<Long,Shape> fields=new HashMap<>();
            final HashSet<Long> code=new HashSet<>();
            final boolean slots;
            boolean graph;
            Shape(long width) {this(width,false);}
            Shape(long width,boolean slots) {this.width=width;this.slots=slots;}
            static Shape slots(Shape target) {
                var s=new Shape(8,true);
                s.fields.put(0L,target);
                return s;
            }
        }
        private record Span(long address,DataHeap.View bytes,Shape shape,
                            DataHeap.Projection projection,long size) {
            Span(long address,DataHeap.View bytes,Shape shape) {this(address,bytes,shape,null,bytes.byteSize());}
            Span(long address,DataHeap.View bytes) {this(address,bytes,null);}
            boolean covers(long p,int width) {
                long offset=p-address;
                return offset>=0 && offset<=size-width;
            }
        }
        static final class Global {
            final DataHeap owner=DataHeap.currentOwner();
            final Span span;
            Global(long address,long size) {
                if(address==0 || size<1) throw new IllegalArgumentException("Invalid guest data range");
                var view=owner.viewTail(address);
                span=view!=null ? new Span(address,view.asSlice(0,size))
                        : new Span(address,null,null,owner.projection(address,size),size);
            }
        }
        // Generated HcrtSymbols methods cannot be used as process-wide
        // address getters. Each root borrows just its own relocation set.
        static long global(String name) {
            var value=scope().globals.get(name);
            if(value==null) throw new IllegalStateException("Undeclared global reference: "+name);
            return value.span.address;
        }
        /** Only populated for graph: contracts. A link needs an aligned
         * *field offset* (the record itself can be packed), the exact I64
         * load, no preceding guest write to the slot, and a live same-heap
         * target. Keep the first view for the call, never renew on reuse. */
        private static final class Graph {
            final TreeMap<Long,Span> links=new TreeMap<>(Long::compareUnsigned);
            final HashSet<Long> changed=new HashSet<>();
            // Code remains opaque even through an overlapping typed argument,
            // a partial load/store or a borrowed result crossing the slot.
            final java.util.TreeSet<Long> code=new java.util.TreeSet<>(Long::compareUnsigned);
            void mask(long address,Shape type) {
                for(long offset:type.code) code.add(address+offset);
                if(code.size()>65536) throw new IllegalStateException("Guest code slot limit");
            }
            Span link(long address,DataHeap.View view,Shape type) {
                if(type!=null && !type.code.isEmpty()) {
                    // This is a grant for one record. Do not expose an
                    // untyped tail that could contain more code fields.
                    view=view.asSlice(0,type.width);
                    mask(address,type);
                }
                var span=new Span(address,view,type);
                links.putIfAbsent(address,span);
                return span;
            }
            void data(long p,long width) {
                if(code.isEmpty()) return;
                var before=code.floor(p+width-1);
                if(before!=null && Long.compareUnsigned(p,before+8)<0)
                    throw new IllegalStateException("Guest code slot is not data");
            }
            int budget=1<<20;
            void write(long p,int width) {
                // A conservative word-granular barrier also catches partial
                // writes and packed pointer slots crossing a word boundary.
                changed.add(p>>>3);
                changed.add((p+width-1)>>>3);
                if(changed.size()>65536) throw new IllegalStateException("Guest graph write limit");
            }
            void follow(DataHeap owner,Span s,long p,long value) {
                if(value==0 || s.shape==null) return;
                var shape=s.shape;
                var target=shape.fields.get(shape.slots?(p-s.address)%8:p-s.address);
                if(target==null) return;
                if(--budget<0) throw new IllegalStateException("Guest graph traversal limit");
                if(changed.contains(p>>>3) || changed.contains((p+7)>>>3)) return;
                if(links.containsKey(value)) {
                    // Preserve the first lease even if a scalar alias came
                    // first; the typed read can only restrict that grant.
                    if(!target.code.isEmpty()) mask(value,target);
                    return;
                }
                var view=owner.follow(s.bytes,value,target.width);
                // Reading an unused null/sentinel pointer is legal. The
                // generated body's actual dereference must find a grant.
                if(view!=null) {
                    if(links.size()>=65536) throw new IllegalStateException("Guest graph size limit");
                    link(value,view,target);
                }
            }
            Span find(long p,int width) {
                var entry=links.floorEntry(p);
                return entry!=null && entry.getValue().covers(p,width)?entry.getValue():null;
            }
        }
        private record Frame(long raw,Span data,Frame next,boolean vector) {}
        private static final ThreadLocal<Scope> active = new ThreadLocal<>();
        // The JVM carrier for a callback is a word, never a data grant.
        // Generated helpers resolve only the caller's synchronous capabilities:
        // nested entries replace the scope and restore its predecessor on close.
        private record Callback(String abi,java.util.function.ToLongFunction<long[]> target) {}
        public static long invokeCallback(long token,String abi,long[] args) {
            var cb=scope().callbacks.get(token);
            if(cb==null || !cb.abi().equals(abi))
                throw new IllegalArgumentException("Unbound or incompatible image callback");
            return cb.target().applyAsLong(args);
        }

        static final class Scope implements AutoCloseable {
            Map<Long,Callback> callbacks=Map.of();
            void bindCallback(long token,String abi,java.util.function.ToLongFunction<long[]> target) {
                if(scope()!=this || token==0) throw new IllegalArgumentException("Invalid image callback");
                if(callbacks.isEmpty()) callbacks=new java.util.HashMap<>();
                var old=callbacks.putIfAbsent(token,new Callback(abi,target));
                if(old!=null && !old.abi().equals(abi))
                    throw new IllegalArgumentException("Ambiguous image callback");
            }
            final DataHeap owner=DataHeap.currentOwner();
            final Scope previous=active.get();
            final Span[] allowed;
            final Graph graph;
            final Map<String,Global> globals;
            Frame top;
            private final DataHeap.GuestBlocks.Pending pending;
            private Span fresh;
            long ownedResult(long pointer,long width) {
                if(scope()!=this || pending==null || top!=null)
                    throw new IllegalStateException("Invalid guest result scope");
                return pending.commit(pointer,width);
            }
            Scope(long[] widths,Object[] args) {this(widths,args,null);}
            Scope(long[] widths,Object[] args,Shape[] types) {this(widths,args,types,Map.of());}
            Scope(long[] widths,Object[] args,Shape[] types,Map<String,Global> globals) {
                this(widths,args,types,globals,null);
            }
            Scope(long[] widths,Object[] args,Shape[] types,Map<String,Global> globals,
                  DataHeap.GuestBlocks.Pending pending) {
                if(pending!=null && (!globals.isEmpty() || types!=null || java.util.Arrays.stream(widths).anyMatch(w->w!=0)))
                    throw new IllegalStateException("An owned constructor cannot borrow inputs");
                this.pending=pending;
                this.globals=Map.copyOf(globals);
                for(var value:this.globals.values())
                    if(value.owner!=owner) throw new IllegalStateException("Foreign HCRT image");
                graph=types==null?null:new Graph();
                allowed=new Span[widths.length];
                for(int i=0;i<widths.length;i++) if(widths[i]!=0) {
                    long address=(long)args[i];
                    // A null optional pointer grants no rights (even if other
                    // parameters are valid). Dereferencing it still fails.
                    if(address==0) continue;
                    var bytes=range(address,widths[i]);
                    Shape type=types==null?null:types[i];
                    if(type!=null && type.width!=widths[i])
                        throw new IllegalStateException("Guest graph root ABI mismatch");
                    allowed[i]=graph==null?new Span(address,bytes):graph.link(address,bytes,type);
                }
                active.set(this);
            }
            // The payload is a frame, never a data operand or a pointer
            // graph. An extra word does not authorize what it points at.
            long pack(long[] words) {
                if(scope()!=this || words.length>16) throw new IllegalArgumentException("Invalid guest varargs");
                long address=beginArgv(words.length);
                for(int i=0;i<words.length;i++)
                    top.data.bytes.set(ValueLayout.JAVA_LONG_UNALIGNED,i*8L,words[i]);
                return address;
            }
            @Override public void close() {
                if(scope()!=this) throw new IllegalStateException("Out-of-order checked memory scope");
                try {
                    while(top!=null) freeFrame(top.raw);
                } finally {
                    if(previous==null) active.remove();
                    else active.set(previous);
                }
            }
        }
        private static Scope scope() {
            Scope scope=active.get();
            if(scope==null || scope.owner!=DataHeap.currentOwner())
                throw new IllegalStateException("Checked memory requires an active guest call");
            return scope;
        }
        private static Span borrow(long p,int width) {
            var scope=scope();
            if(scope.graph!=null) scope.graph.data(p,width);
            for(var f=scope.top;f!=null;f=f.next) if(f.data.covers(p,width)) return f.data;
            if(scope.fresh!=null && scope.fresh.covers(p,width)) {
                scope.pending.check();
                return scope.fresh;
            }
            if(scope.graph!=null) {
                var linked=scope.graph.find(p,width);
                if(linked!=null) return linked;
            }
            for(var span:scope.allowed) if(span!=null && span.covers(p,width)) return span;
            for(var value:scope.globals.values()) if(value.span.covers(p,width)) return value.span;
            throw new IndexOutOfBoundsException("Access outside checked HCRT operands");
        }

        /** The only allocating edge in a checked leaf. Authority comes from
         * this creation site, not from resolving the returned word later. */
        public static long allocateResult(long size,long task) {
            var call=scope();
            if(call.pending==null) throw new IllegalStateException("No owned result contract");
            var view=call.pending.allocate(size,task);
            if(view==null) return 0;
            long address=view.address();
            call.fresh=new Span(address,view);
            return address;
        }

        /** Called at every generated pointer return, including direct calls
         * inside an AOT closure. Reuse an existing typed grant: looking up
         * the numeric result in the heap could silently change its parent,
         * authorize a stale/reused slot, or let a local escape its frame. */
        public static long borrowResult(long p,long parent,long width) {
            var active=scope();
            if(width<=0 || width>65536) throw new IllegalArgumentException("Invalid guest result width");
            if(p==0) return 0;
            if(parent==0 || Long.compareUnsigned(p,parent)<0)
                throw new IndexOutOfBoundsException("Result precedes its guest parent");
            var span=borrow(parent,1);
            if(span==active.fresh || span.projection!=null || !span.covers(p,(int)width))
                throw new IndexOutOfBoundsException("Result outside its guest parent");
            for(var frame=active.top;frame!=null;frame=frame.next)
                if(frame.data==span) throw new IllegalStateException("Checked frame result");
            // asSlice validates the retained allocation's identity under
            // the heap lock, even when the slot was freed and recycled.
            if(active.graph!=null) active.graph.data(p,width);
            span.bytes.asSlice(p-span.address,width);
            return p;
        }

        /** Checked argument storage for a generated direct call. The payload
         * has precisely argc slots, including a non-null empty vector. */
        public static long beginArgv(long count) {
            if(count<0 || count>16) throw new IllegalArgumentException("Invalid guest varargs count");
            var scope=scope();
            long size=count*Long.BYTES;
            allocateFrame(Math.max(1,size),0);
            var f=scope.top;
            Span data=size==0?new Span(f.data.address,f.data.bytes.asSlice(0,0)):f.data;
            scope.top=new Frame(f.raw,data,f.next,true);
            return data.address;
        }
        public static void endArgv(long address) {
            var f=scope().top;
            if(f==null || !f.vector || f.data.address!=address)
                throw new IllegalStateException("Unbalanced guest argument vector");
            freeFrame(f.raw);
        }

        public static long allocateFrame(long size,long padding) {
            if(size<1 || size>65536 || padding<0 || padding>15)
                throw new IllegalArgumentException("Invalid checked frame");
            var scope=scope();
            long raw=DataHeap.enterFrame((int)(size+15+padding));
            if(raw==0) throw new OutOfMemoryError("HolyC checked frame");
            try {
                long low=((raw+15)&~15L)+padding;
                var frame=new Span(low,range(low,size).asSlice(0,size));
                scope.top=new Frame(raw,frame,scope.top,false);
                return raw;
            } catch(Throwable failure) {
                DataHeap.leaveFrame(raw);
                throw failure;
            }
        }
        public static void freeFrame(long raw) {
            var scope=scope();
            // The AIR catch-all frees its own private frame on an exception
            // before the outer Scope closes. Only compiler-created argument
            // vectors above that exact frame may be unwound with it.
            var target=scope.top;
            while(target!=null && target.raw!=raw && target.vector) target=target.next;
            if(target==null || target.raw!=raw)
                throw new IllegalStateException("Unbalanced checked frame");
            while(scope.top!=target) {
                DataHeap.leaveFrame(scope.top.raw);
                scope.top=scope.top.next;
            }
            scope.top=scope.top.next;
            DataHeap.leaveFrame(raw);
        }

        public static long loadI8(long p) {
            var s=borrow(p,1); return s.projection==null ? s.bytes.get(ValueLayout.JAVA_BYTE,p-s.address)
                    : s.projection.get(p,0x11);
        }
        public static long loadI16(long p) {
            var s=borrow(p,2); return s.projection==null ? s.bytes.get(ValueLayout.JAVA_SHORT_UNALIGNED,p-s.address)
                    : s.projection.get(p,0x12);
        }
        public static long loadI32(long p) {
            var s=borrow(p,4); return s.projection==null ? s.bytes.get(ValueLayout.JAVA_INT_UNALIGNED,p-s.address)
                    : s.projection.get(p,0x14);
        }
        public static long load64(long p) {
            var s=borrow(p,8);
            if(s.projection!=null) return s.projection.get(p,8);
            if(s.shape==null) return s.bytes.get(ValueLayout.JAVA_LONG_UNALIGNED,p-s.address);
            var active=scope();
            synchronized(active.owner) {
                long value=s.bytes.get(ValueLayout.JAVA_LONG_UNALIGNED,p-s.address);
                active.graph.follow(active.owner,s,p,value);
                return value;
            }
        }
        public static long loadU8(long p) {return loadI8(p)&255L;}
        public static long loadU16(long p) {return loadI16(p)&65535L;}
        public static long loadU32(long p) {return loadI32(p)&0xffffffffL;}
        public static float loadF32(long p) {return Float.intBitsToFloat((int)loadI32(p));}
        public static double loadF64(long p) {
            var s=borrow(p,8);
            return Double.longBitsToDouble(s.projection==null ? s.bytes.get(ValueLayout.JAVA_LONG_UNALIGNED,p-s.address)
                    : s.projection.get(p,8));
        }
        private static Span writable(long p,int width) {
            var s=borrow(p,width);
            var graph=scope().graph;
            if(graph!=null) graph.write(p,width);
            return s;
        }
        public static void store8(long p,long n) {
            var s=writable(p,1);
            if(s.projection!=null) s.projection.set(p,n,1);
            else s.bytes.set(ValueLayout.JAVA_BYTE,p-s.address,(byte)n);
        }
        public static void store16(long p,long n) {
            var s=writable(p,2);
            if(s.projection!=null) s.projection.set(p,n,2);
            else s.bytes.set(ValueLayout.JAVA_SHORT_UNALIGNED,p-s.address,(short)n);
        }
        public static void store32(long p,long n) {
            var s=writable(p,4);
            if(s.projection!=null) s.projection.set(p,n,4);
            else s.bytes.set(ValueLayout.JAVA_INT_UNALIGNED,p-s.address,(int)n);
        }
        public static void store64(long p,long n) {
            var s=writable(p,8);
            if(s.projection!=null) s.projection.set(p,n,8);
            else s.bytes.set(ValueLayout.JAVA_LONG_UNALIGNED,p-s.address,n);
        }
        public static void storeF32(long p,float n) {store32(p,Float.floatToRawIntBits(n));}
        public static void storeF64(long p,double n) {store64(p,Double.doubleToRawLongBits(n));}
    }

    // STK_MemCpy is memmove. Resolve *both* complete spans before mutating
    // either; MemorySegment.copy preserves the original overlapping bytes.
    public static long MemCpy(long dst,long src,long count) {
        if(count!=0) DataHeap.View.copy(range(src,count),0,range(dst,count),0,count);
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
    private static DataHeap.View queue(long address) {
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
        store(addr,Double.doubleToRawLongBits(value),8);
    }
    public static long load(long addr,int mode) {
        return DataHeap.currentOwner().load(addr,mode);
    }
    public static void store(long addr,long bits,int width) {
        DataHeap.currentOwner().store(addr,bits,width);
    }
}
