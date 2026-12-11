package aiwnios.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.foreign.ValueLayout;

/** Actual data memory belongs to the calling guest, not the compiler heap. */
public final class LiveArrayOracle {
    public static void main(String[] args) throws Throwable {
        var module=LoopHost.compile(Files.readAllBytes(Path.of(args[0])));
        try(var heap=new DataHeap(65536); var scope=heap.enter(heap.registerHeap())) {
            long array=DataHeap.calloc(32,0);
            long bytes=DataHeap.calloc(4,0);
            long[] start={12,-7,63,-128};
            for(int i=0;i<4;i++) heap.allocation(array).setAtIndex(ValueLayout.JAVA_LONG,i,start[i]);
            for(int i=0;i<4;i++) {
                long n=module.invoke("BumpCell",array,i,3*i-7);
                long sum=module.invoke("SumCells",array,4);
                long v=module.invoke("WriteByte",bytes,i,130+i*145);
                System.out.printf("array %d %d %d %d%n",i,n,sum,v);
            }
            if(module.invoke("SumCells",array+8,3)!=-75)
                throw new AssertionError("Wrong result for interior pointer");
            for(long p:new long[]{0,array+31,array+32}) {
                try { module.invoke("BumpCell",p,0,1); }
                catch(IndexOutOfBoundsException expected) { continue; }
                throw new AssertionError("Out-of-range pointer was accepted");
            }
        }
    }
}
