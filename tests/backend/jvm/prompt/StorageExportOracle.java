package aiwnios.runtime;

import java.lang.invoke.MethodHandle;
import java.util.HashMap;

/** Exercise the checked handles, not the unwrapped generated storage methods. */
public final class StorageExportOracle {
    private static void reject(MethodHandle method, Object... args) throws Throwable {
        try {
            method.invokeWithArguments(args);
        } catch (IndexOutOfBoundsException expected) {
            return;
        }
        throw new AssertionError("Incomplete guest operand accepted");
    }

    private static void readOnlyGlobals(DataHeap heap) throws Exception {
        try(var arena=java.lang.foreign.Arena.ofConfined()) {
            var bytes=arena.allocate(16,8);
            long address=bytes.address();
            bytes.set(java.lang.foreign.ValueLayout.JAVA_LONG,0,-13L);
            bytes.set(java.lang.foreign.ValueLayout.JAVA_DOUBLE,8,2.25);
            try(var scope=heap.publishReadOnly(address,bytes.byteSize(),air.runtime.NativeMemory::load)) {
                if(LiveDataMemory.load(address,8)!=-13 || LiveDataMemory.load(address,0x11)!=-13 ||
                   LiveDataMemory.loadF64(address+8)!=2.25) throw new AssertionError("Wrong typed read of global view");
                try {
                    LiveDataMemory.load(address+15,2);
                    throw new AssertionError("Read outside a published global");
                } catch(IndexOutOfBoundsException expected) {}
                try {
                    LiveDataMemory.store(address,0,8);
                    throw new AssertionError("Write into host global permitted");
                } catch(IndexOutOfBoundsException expected) {}
            }
            try {
                LiveDataMemory.load(address,8);
                throw new AssertionError("Closed global view remained readable");
            } catch(IndexOutOfBoundsException expected) {}
        }
    }

    private static void interiorScalars() {
        long base=DataHeap.calloc(17,0);
        try {
            LiveDataMemory.store(base+1,0x80ff,2);
            if(LiveDataMemory.load(base+1,2)!=0x80ff || LiveDataMemory.load(base+1,0x12)!=-32513)
                throw new AssertionError("Unaligned signed or unsigned scalar read");
            LiveDataMemory.storeF64(base+9,3.5);
            if(LiveDataMemory.loadF64(base+9)!=3.5) throw new AssertionError("F64 at payload end");
            try {
                LiveDataMemory.store(base+10,0,8);
                throw new AssertionError("Truncated interior store");
            } catch(IndexOutOfBoundsException expected) {}
            if(LiveDataMemory.loadF64(base+9)!=3.5) throw new AssertionError("Rejected store changed payload");
        } finally { DataHeap.free(base); }
        try {
            LiveDataMemory.load(base+1,2);
            throw new AssertionError("Interior access after Free");
        } catch(IndexOutOfBoundsException expected) {}
    }

    private static void writableGlobals(DataHeap heap,long allocation) throws Exception {
        try(var arena=java.lang.foreign.Arena.ofConfined()) {
            var bytes=arena.allocate(16,8);
            long addr=bytes.address();
            try(var scope=heap.publishScalars(bytes)) {
                LiveDataMemory.store(addr+3,0xFEDC,2);
                if(LiveDataMemory.load(addr+3,2)!=0xFEDC || bytes.get(java.lang.foreign.ValueLayout.JAVA_SHORT_UNALIGNED,3)!=(short)0xFEDC)
                    throw new AssertionError("Writable global offset was lost");
                LiveDataMemory.store(addr,83,1);
                LiveDataMemory.storeF64(addr+8,2.25);
                if(LiveDataMemory.load(addr,1)!=83 || LiveDataMemory.loadF64(addr+8)!=2.25)
                    throw new AssertionError("Wrong typed read of writable global");
                try {
                    LiveDataMemory.store(addr+15,0,2);
                    throw new AssertionError("Store outside a published global");
                } catch(IndexOutOfBoundsException expected) {}
                try {
                    LiveDataMemory.MemCpy(addr,allocation,1);
                    throw new AssertionError("Bulk write into published global");
                } catch(IndexOutOfBoundsException expected) {}
            }
            try {
                LiveDataMemory.store(addr,0,1);
                throw new AssertionError("Closed global view remained writable");
            } catch(IndexOutOfBoundsException expected) {}
        }
    }

    public static void main(String[] args) throws Throwable {
        var loader = StorageExportOracle.class.getClassLoader();
        var methods = new HashMap<String, MethodHandle>();
        for (var entry : KernelExports.desktop(loader, Class.forName("HcrtGamePrimitives")))
            methods.put(entry.signature().name(), entry.handle());
        try (var heap = new DataHeap(256L * 1024); var scope = heap.enter(heap.registerHeap())) {
            long left = DataHeap.calloc(8, 0), right = DataHeap.calloc(8, 0);
            interiorScalars();
            readOnlyGlobals(heap);
            writableGlobals(heap,left);
            LiveDataMemory.store(left, 51, 8);
            for (String name : new String[]{"SwapU8", "SwapU16", "SwapU32", "SwapI64"}) {
                int width = switch (name) { case "SwapU8" -> 1; case "SwapU16" -> 2; case "SwapU32" -> 4; default -> 8; };
                long truncated = right + 9 - width;
                reject(methods.get(name), left, truncated);
                reject(methods.get(name), truncated, left);
            }
            reject(methods.get("DCSymmetrySet"), right, 1L, 2L, 4L, 8L);
            reject(methods.get("DCReflect"), 0L, left, left, left);
            reject(methods.get("ClipLine"), left, left, right, right + 1, 0L, 0L, 10L, 10L);
            DataHeap.free(right);
            reject(methods.get("SwapI64"), left, right);
            if (LiveDataMemory.load(left, 8) != 51)
                throw new AssertionError("A rejected operation modified its first operand");
        }
        System.out.println("Storage exports rejected truncated and expired operands before writes.");
    }
}
