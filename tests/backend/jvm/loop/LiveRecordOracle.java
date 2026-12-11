package aiwnios.runtime;

import java.nio.file.Files;
import java.nio.file.Path;

/** Packed source-defined fields use HolyC layout (size 9, including an
 * unaligned word), not a layout reconstructed from source in Java. */
public final class LiveRecordOracle {
    public static void main(String[] args) throws Throwable {
        var module=LoopHost.compile(Files.readAllBytes(Path.of(args[0])));
        try(var heap=new DataHeap(65536); var scope=heap.enter(heap.registerHeap())) {
            long rows=DataHeap.calloc(27,0);
            long union=DataHeap.calloc(8,0);
            LiveDataMemory.store(union,0x0102030405060708L,8);
            for(int i=0;i<3;i++) {
                long first=module.invoke("UpdateHeader",rows+9L*i,270+i,400-i);
                long update=module.invoke("HeaderAt",rows,i,17*i);
                long overlaid=module.invoke("UpdateLow",union,64+i);
                long reread=LiveDataMemory.load(rows+9L*i+1,8);
                System.out.printf("record %d %d %d %d %d%n",i,first,update,overlaid,reread);
            }
            // No silent lowering of an unknown field, including in otherwise valid code.
            try {LoopHost.compile("class A {I64 n;}; I64 F(A *p){return p->missing;}".getBytes());}
            catch(IllegalArgumentException expected) {return;}
            throw new AssertionError("Missing HolyC field accepted");
        }
    }
}
