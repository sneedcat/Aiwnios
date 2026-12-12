package aiwnios.runtime;

import air.runtime.NativeCalls;
import air.runtime.NativeMemory;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Checked call boundaries for the original AIR-emitted HolyC raster routines. */
public final class HcrtRaster {
    private static final ValueLayout.OfLong LONG=ValueLayout.JAVA_LONG_UNALIGNED;
    private static final ValueLayout.OfInt INT=ValueLayout.JAVA_INT_UNALIGNED;

    private HcrtRaster() {}

    private static final class Layout {
        static final long[] ABI = read();
        private static long[] read() {
            try {
                var layout=Class.forName("HcrtRasterLayout");
                var abi=MethodHandles.publicLookup().findStatic(layout,"RasterAbi",MethodType.methodType(long.class,long.class));
                var values=new long[25];
                for(int i=0;i<values.length;i++) values[i]=(long)abi.invokeExact((long)i);
                return values;
            } catch(Throwable failure) { throw new ExceptionInInitializerError(failure); }
        }
    }

    private static MemorySegment range(long address,long size) {
        var tail=DataHeap.currentOwner().allocationTail(address);
        if(tail==null || size<0 || tail.byteSize()<size)
            throw new IllegalArgumentException("Invalid guest raster storage");
        return tail.asSlice(0,size);
    }

    private static long read(long pointer) {
        if(NativeMemory.frameBytesRemaining(pointer)>=8) return NativeMemory.load(pointer,8);
        return range(pointer,8).get(LONG,0);
    }

    private static void write(long pointer,long value) {
        if(NativeMemory.frameBytesRemaining(pointer)>=8) NativeMemory.store(pointer,value,8);
        else range(pointer,8).set(LONG,0,value);
    }

    /** The native-to-JVM boot exporter borrows only three fixed-size words
     * here. The managed callback sees heap-owned slots, not the AIR raw frame.
     * Already managed guest pointers retain address identity. */
    public static void borrowTransform(long target,long dc,long x,long y,long z) {
        // The common case is three distinct words in one or more live AIR
        // frames. Borrow a single checked guest block and address it directly
        // rather than looking the same temporary up for each coordinate.
        if(x!=y && x!=z && y!=z && NativeMemory.frameBytesRemaining(x)>=8 &&
                NativeMemory.frameBytesRemaining(y)>=8 && NativeMemory.frameBytesRemaining(z)>=8) {
            long base=DataHeap.enterFrame(24);
            if(base==0) throw new OutOfMemoryError("HolyC coordinate borrow");
            try {
                var cells=DataHeap.currentOwner().allocation(base);
                cells.set(LONG,0,NativeMemory.load(x,8));
                cells.set(LONG,8,NativeMemory.load(y,8));
                cells.set(LONG,16,NativeMemory.load(z,8));
                NativeCalls.invokeManaged(target,new long[]{dc,base,base+8,base+16},"JJJJ:J");
                NativeMemory.store(x,bounded(cells.get(LONG,0),1L<<24),8);
                NativeMemory.store(y,bounded(cells.get(LONG,8),1L<<24),8);
                NativeMemory.store(z,bounded(cells.get(LONG,16),1L<<20),8);
            } finally {DataHeap.leaveFrame(base);}
            return;
        }
        long[] source={x,y,z}, addresses={x,y,z}, values={read(x),read(y),read(z)};
        long cells=0;
        try {
            for(int i=0;i<3;i++) {
                if(NativeMemory.frameBytesRemaining(source[i])<8) continue;
                if(cells==0) {
                    cells=DataHeap.enterFrame(24);
                    if(cells==0) throw new OutOfMemoryError("HolyC coordinate borrow");
                }
                addresses[i]=cells+8L*i;
                for(int j=0;j<i;j++) if(source[i]==source[j]) addresses[i]=addresses[j];
                write(addresses[i],values[i]);
            }
            NativeCalls.invokeManaged(target,new long[]{dc,addresses[0],addresses[1],addresses[2]},"JJJJ:J");
            for(int i=0;i<3;i++) {
                // Near-plane perspective can turn a valid world coordinate
                // into a far off-screen point. Keep spare bits for the
                // 32:32 delta and let the guest rasterizer clip the result.
                long after=bounded(read(addresses[i]),i<2 ? 1L<<24 : 1L<<20);
                if(addresses[i]!=source[i]) write(source[i],after);
            }
        } finally {
            if(cells!=0) DataHeap.leaveFrame(cells);
        }
    }

    public static void borrowLighting(long target,long dc,long a,long b,long c,long color) {
        int bytes=Math.toIntExact(Layout.ABI[20]);
        var owner=DataHeap.currentOwner();
        if(owner.containsRange(a,bytes) && owner.containsRange(b,bytes) && owner.containsRange(c,bytes)) {
            NativeCalls.invokeManaged(target,new long[]{dc,a,b,c,color},"JJJJJ:J");
            return;
        }
        long[] source={a,b,c}, points={a,b,c};
        long copy=0;
        try {
            for(int i=0;i<3;i++) {
                if(NativeMemory.frameBytesRemaining(source[i])<bytes) {
                    range(source[i],bytes);
                    continue;
                }
                if(copy==0) {
                    copy=DataHeap.enterFrame(bytes*3);
                    if(copy==0) throw new OutOfMemoryError("HolyC lighting borrow");
                }
                points[i]=copy+bytes*i;
                for(int j=0;j<i;j++) if(source[i]==source[j]) points[i]=points[j];
                var before=MemorySegment.ofArray(NativeMemory.readFrame(source[i],bytes));
                MemorySegment.copy(before,0,range(points[i],bytes),0,bytes);
            }
            NativeCalls.invokeManaged(target,new long[]{dc,points[0],points[1],points[2],color},"JJJJJ:J");
            for(int i=0;i<3;i++)
                if(source[i]!=points[i])
                    NativeMemory.writeFrame(source[i],range(points[i],bytes).toArray(ValueLayout.JAVA_BYTE),bytes);
        } finally { if(copy!=0) DataHeap.leaveFrame(copy); }
    }

    private static long point(long address) {
        points(1,address);
        return address;
    }

    private static void points(long count,long address) {
        if(count<0 || count>8192) throw new IllegalArgumentException("Invalid HolyC point count");
        if(count==0) return;
        long width=Layout.ABI[20];
        var data=range(address,count*width);
        for(long i=0;i<count;i++) for(long k=0;k<3;k++) bounded(data.get(INT,i*width+4*k));
    }

    static void indices(long vertices,long faces,MemorySegment data) {
        long width=Layout.ABI[21], member=Layout.ABI[22];
        for(long i=0;i<faces;i++) for(long j=0;j<3;j++) {
            int vertex=data.get(INT,i*width+member+4*j);
            if(vertex<0 || vertex>=vertices)
                throw new IllegalArgumentException("HolyC mesh index outside vertex list");
        }
    }

    private static long polygon(MethodHandle generated,long dc,long count,long vertices) throws Throwable {
        points(count,vertices);
        return (long)generated.invokeExact(context(false,dc),count,vertices);
    }

    private static long mesh(MethodHandle generated,long dc,long count,long vertices,long faces,long triangles)
                             throws Throwable {
        points(count,vertices);
        if(faces<0 || faces>8192) throw new IllegalArgumentException("Invalid HolyC triangle count");
        if(faces!=0) indices(count,faces,range(triangles,faces*Layout.ABI[21]));
        return (long)generated.invokeExact(context(false,dc),count,vertices,faces,triangles);
    }

    static long bounded(long value) {
        // Original raster steps use 32:32 fixed point and signed pixel
        // counts. Reject values that can overflow that representation.
        return bounded(value,1L<<20);
    }

    private static long bounded(long value,long limit) {
        if(value < -limit || value > limit)
            throw new IllegalArgumentException("HolyC raster coordinates exceed supported extent");
        return value;
    }

    static long context(boolean image,long address) {
        var abi=Layout.ABI;
        if(address==0 && !image)
            address=HcrtGraphics.defaultRasterContext(abi[11]);
        var dc=range(address,abi[0]);
        if(Integer.toUnsignedLong(dc.get(INT,abi[17]))!=abi[18])
            throw new IllegalArgumentException("Invalid guest device context");
        long width=dc.get(INT,abi[1]), stride=dc.get(INT,abi[2]), height=dc.get(INT,abi[3]);
        long flags=Integer.toUnsignedLong(dc.get(INT,abi[4]));
        if(width<0 || width>8192 || height<0 || height>8192 || stride!=((width+7)&~7L))
            throw new IllegalArgumentException("Invalid guest device dimensions");
        if(width==0 || height==0)
            throw new IllegalArgumentException("Empty guest device context");
        long pixels=stride*height, body=dc.get(LONG,abi[5]), depth=dc.get(LONG,abi[6]);
        if(image || (flags&abi[14])==0) range(body,pixels);
        if(depth!=0) range(depth,4*pixels);
        if((flags&abi[13])!=0) range(dc.get(LONG,abi[7]),abi[12]);
        if(!image) {
            long brush=dc.get(LONG,abi[8]);
            if(brush!=0) context(true,brush);
            if((flags&abi[15])!=0) {
                range(dc.get(LONG,abi[9]),16*8);
                if(dc.get(LONG,abi[10])==0) throw new IllegalArgumentException("Missing managed transform");
            }
            bounded(dc.get(INT,abi[16]));
        }
        return address;
    }

    static long layout(int field) { return Layout.ABI[field]; }

    static long spriteContext(long address) {
        long dc=context(false,address);
        var abi=Layout.ABI;
        var state=range(dc,abi[0]);
        range(state.get(LONG,abi[9]),16*8);
        if(state.get(LONG,abi[10])==0) throw new IllegalArgumentException("Missing managed sprite transform");
        return dc;
    }

    public static MethodHandle checked(String name,MethodHandle method) throws ReflectiveOperationException {
        var lookup=MethodHandles.lookup();
        var validate=lookup.findStatic(HcrtRaster.class,"context",MethodType.methodType(long.class,boolean.class,long.class));
        var coordinate=lookup.findStatic(HcrtRaster.class,"bounded",MethodType.methodType(long.class,long.class));
        var word=lookup.findStatic(HcrtRaster.class,"pointer",MethodType.methodType(long.class,long.class));
        var dest=MethodHandles.insertArguments(validate,0,false);
        var image=MethodHandles.insertArguments(validate,0,true);
        return switch(name) {
            case "GrFillPoly3","Gr3Mesh" -> {
                var guarded=lookup.findStatic(HcrtRaster.class,name.equals("Gr3Mesh")?"mesh":"polygon",
                    method.type().insertParameterTypes(0,MethodHandle.class));
                yield guarded.bindTo(method);
            }
            case "GrFillTri0" -> {
                var p=lookup.findStatic(HcrtRaster.class,"point",MethodType.methodType(long.class,long.class));
                yield MethodHandles.filterArguments(method,0,dest,p,p,p);
            }
            case "GrLine3","GrLineFat3","GrFillSemiCircle","GrFillCircle","GrPlot3","GrPlot3B","GrRect3",
                 "GrHLine","GrVLine","GrPeek","GrPlot" -> {
                for(int i=1;i<method.type().parameterCount();i++)
                    method=MethodHandles.filterArguments(method,i,coordinate);
                yield MethodHandles.filterArguments(method,0,dest);
            }
            case "GrBlot","GrBlot3" -> {
                int last=method.type().parameterCount()-1;
                for(int i=1;i<last;i++) method=MethodHandles.filterArguments(method,i,coordinate);
                yield MethodHandles.filterArguments(MethodHandles.filterArguments(method,last,image),0,dest);
            }
            case "GrClamp","DCClipLine" -> MethodHandles.filterArguments(
                MethodHandles.filterArguments(MethodHandles.filterArguments(method,5,coordinate,coordinate),
                    1,word,word,word,word),0,dest);
            default -> throw new IllegalArgumentException("No reviewed raster ABI for "+name);
        };
    }

    static String verify() {
        try { return verifyFixture(); }
        catch(RuntimeException | Error failure) { throw failure; }
        catch(Throwable failure) { throw new IllegalStateException("Verify original HolyC raster",failure); }
    }

    private static String verifyFixture() throws Throwable {
        var g=Class.forName("HcrtCompiledGraphics");
        var test=Class.forName("HcrtRasterCheck");
        var raster=Class.forName("HcrtRaster3D");
        var lookup=MethodHandles.publicLookup();
        var n=lookup.findStatic(g,"DCNew",MethodType.methodType(long.class,long.class,long.class,long.class,long.class));
        var drop=lookup.findStatic(g,"DCDel",MethodType.methodType(void.class,long.class));
        var sample=lookup.findStatic(test,"Raster3DCheck",MethodType.methodType(long.class,long.class));
        var transform=lookup.findStatic(test,"RasterTransform",
            MethodType.methodType(void.class,long.class,long.class,long.class,long.class));
        transform=MethodHandles.filterReturnValue(transform,MethodHandles.constant(long.class,0L));
        var plot=checked("GrPlot3",lookup.findStatic(raster,"GrPlot3",
            MethodType.methodType(long.class,long.class,long.class,long.class,long.class)));
        long address=(long)n.invokeExact(64L,64L,0L,0L);
        try(var callback=NativeCalls.registerManaged(transform,"JJJJ:J")) {
            var abi=Layout.ABI;
            var dc=range(address,abi[0]);
            long z=DataHeap.malloc(4*4096,0);
            if(z==0) throw new OutOfMemoryError("HolyC raster depth fixture");
            dc.set(LONG,abi[6],z);
            var depth=range(z,4*4096);
            for(long i=0;i<4096;i++) depth.setAtIndex(INT,i,Integer.MAX_VALUE);
            dc.set(LONG,abi[10],callback.handle());
            long result=(long)sample.invokeExact(address);
            var pixel=range(dc.get(LONG,abi[5]),4096);
            try {
                long unexpected=(long)plot.invokeExact(address+abi[0]-1,0L,0L,0L);
                throw new AssertionError("Truncated device accepted: "+unexpected);
            } catch(IllegalArgumentException rejected) {}
            var sha=java.security.MessageDigest.getInstance("SHA-256");
            sha.update(pixel.asByteBuffer());
            sha.update(depth.asByteBuffer());
            return "boot-graphics-raster3d "+result+" "+java.util.HexFormat.of().formatHex(sha.digest());
        } finally { drop.invokeExact(address); }
    }

    static String verifyMesh() {
        try {
            var g=Class.forName("HcrtCompiledGraphics");
            var test=Class.forName("HcrtMeshCheck");
            var mesh=Class.forName("HcrtRasterMesh");
            var lookup=MethodHandles.publicLookup();
            var n=lookup.findStatic(g,"DCNew",MethodType.methodType(long.class,long.class,long.class,long.class,long.class));
            var drop=lookup.findStatic(g,"DCDel",MethodType.methodType(void.class,long.class));
            var sample=lookup.findStatic(test,"MeshRasterCheck",MethodType.methodType(long.class,long.class));
            var draw=checked("Gr3Mesh",lookup.findStatic(mesh,"Gr3Mesh",
                MethodType.methodType(long.class,long.class,long.class,long.class,long.class,long.class)));
            long address=(long)n.invokeExact(64L,64L,0L,0L);
            try {
                var abi=Layout.ABI;
                var dc=range(address,abi[0]);
                long z=DataHeap.malloc(4*4096,0);
                if(z==0) throw new OutOfMemoryError("HolyC mesh depth fixture");
                dc.set(LONG,abi[6],z);
                var depth=range(z,4*4096);
                for(long i=0;i<4096;i++) depth.setAtIndex(INT,i,Integer.MAX_VALUE);
                long result=(long)sample.invokeExact(address);
                var pixel=range(dc.get(LONG,abi[5]),4096);
                long vertices=DataHeap.calloc(abi[20],0), face=DataHeap.calloc(abi[21],0);
                try {
                    range(face,abi[21]).set(INT,abi[22],500);
                    long unexpected=(long)draw.invokeExact(address,1L,vertices,1L,face);
                    throw new AssertionError("Invalid vertex index drawn: "+unexpected);
                } catch(IllegalArgumentException rejected) {
                } finally {DataHeap.free(face);DataHeap.free(vertices);}
                var sha=java.security.MessageDigest.getInstance("SHA-256");
                sha.update(pixel.asByteBuffer());
                sha.update(depth.asByteBuffer());
                return "boot-graphics-mesh "+result+" "+java.util.HexFormat.of().formatHex(sha.digest());
            } finally { drop.invokeExact(address); }
        } catch(RuntimeException | Error failure) { throw failure; }
        catch(Throwable failure) { throw new IllegalStateException("Verify original HolyC mesh raster",failure); }
    }

    private static long pointer(long address) {
        range(address,8);
        return address;
    }
}
