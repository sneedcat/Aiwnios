package aiwnios.runtime;

import java.io.IOException;
import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/** Relink the already compiled AIR code of a trusted boot module. Only the
 * memory/service imports change. The original boot class is left untouched;
 * the prompt never calls its unchecked native memory ABI with live data. */
final class BoundedLinks {
    private static final String ALLOC="aiwnios/runtime/DataHeap.objectPart:(JJ)J";
    private static final String FREE="aiwnios/runtime/HcrtDolDoc.free:(J)V";
    private static final ClassDesc REGION=GuestArena.class.describeConstable().orElseThrow();

    private enum Route { SELF, REGION, VALUE, UNAVAILABLE }
    private static String key(InvokeInstruction edge) {
        return edge.owner().asInternalName()+"."+edge.name().stringValue()+":"+edge.type().stringValue();
    }
    private static Route route(String owner,InvokeInstruction edge) {
        if(edge.opcode()!=Opcode.INVOKESTATIC) {
            if(edge.opcode()==Opcode.INVOKESPECIAL && Set.of("java/lang/IndexOutOfBoundsException.<init>:()V",
                    "java/lang/ArithmeticException.<init>:()V").contains(key(edge))) return Route.VALUE;
            throw new IllegalStateException("Unexpected nonstatic AIR edge "+key(edge));
        }
        if(owner.equals(edge.owner().asInternalName())) return Route.SELF;
        return switch(key(edge)) {
            case ALLOC, FREE, "aiwnios/runtime/HcrtDolDoc.copy:(JJJ)J",
                 "aiwnios/runtime/HcrtDolDoc.stringCopy:(JJ)J","aiwnios/runtime/HcrtDolDoc.blkdev:()J",
                 "aiwnios/runtime/HcrtDolDoc.length:(J)J","aiwnios/runtime/HcrtDolDoc.checkViewerPath:(JJ)V",
                 "air/runtime/ModuleBlobs.address:(Ljava/lang/Class;ILjava/lang/String;I)J",
                 "HcrtCompiledGraphics.DCDel:(J)V","air/runtime/TaskContext.load:(IJ)J",
                 "air/runtime/NativeMemory.allocateFrame:(JJ)J","air/runtime/NativeMemory.freeFrame:(J)V",
                 "air/runtime/NativeMemory.load64:(J)J","air/runtime/NativeMemory.loadI32:(J)J",
                 "air/runtime/NativeMemory.loadU32:(J)J","air/runtime/NativeMemory.loadI16:(J)J",
                 "air/runtime/NativeMemory.loadU16:(J)J","air/runtime/NativeMemory.loadI8:(J)J",
                 "air/runtime/NativeMemory.loadU8:(J)J","air/runtime/NativeMemory.loadF64:(J)D",
                 "air/runtime/NativeMemory.store64:(JJ)V","air/runtime/NativeMemory.store32:(JJ)V",
                 "air/runtime/NativeMemory.store16:(JJ)V","air/runtime/NativeMemory.store8:(JJ)V",
                 "air/runtime/NativeMemory.storeF64:(JD)V","air/runtime/NativeMemory.bitOp:(JJI)J",
                 "air/runtime/NativeMemory.bitOpFrame:(JJIJJ)J" -> Route.REGION;
            case "aiwnios/runtime/HcrtTaskRuntime.breakUnlock:(J)J", "HcrtCompiledGraphics.Blink:(D)J",
                 "aiwnios/runtime/HcrtDolDoc.leftClick:()J","aiwnios/runtime/HcrtDolDoc.seconds:()D",
                 "java/lang/Double.doubleToRawLongBits:(D)J","java/lang/Double.longBitsToDouble:(J)D",
                 "java/lang/Long.compareUnsigned:(JJ)I","java/lang/Math.abs:(J)J",
                 "java/lang/Math.min:(JJ)J","java/lang/Math.max:(JJ)J" -> Route.VALUE;
            default -> Route.UNAVAILABLE;
        };
    }

    private record Trap(String name,MethodTypeDesc type) {}
    private static byte[] project(ClassModel klass,String target) {
        var traps=new LinkedHashMap<String,Trap>();
        var next=ClassDesc.of(target);
        var original=klass.thisClass().asInternalName();
        var edit=ClassTransform.transformingMethodBodies((code,item)->{
            if(item instanceof InvokeDynamicInstruction || item instanceof FieldInstruction)
                throw new IllegalStateException("Unexpected AIR instruction in "+original);
            if(item instanceof ConstantInstruction.LoadConstantInstruction load && load.constantValue() instanceof ClassDesc type &&
                type.descriptorString().equals("L"+original+";")) {code.ldc(next);return;}
            if(!(item instanceof InvokeInstruction edge)) {code.with(item);return;}
            var name=edge.name().stringValue();
            var type=edge.typeSymbol();
            switch(route(original,edge)) {
                case SELF -> code.invokestatic(next,name,type);
                case REGION -> code.invokestatic(REGION,name,type);
                case VALUE -> code.with(item);
                case UNAVAILABLE -> {
                    // A UI, device, file or callback edge in an untaken branch
                    // does not prevent linking. Executing it always fails closed.
                    var trap=traps.computeIfAbsent(key(edge),k->new Trap("$missing"+traps.size(),type));
                    code.invokestatic(next,trap.name(),trap.type());
                }
            }
        }).andThen(ClassTransform.endHandler(builder->{
            var failure=ClassDesc.of("java.lang.UnsupportedOperationException");
            traps.forEach((edge,stub)->builder.withMethodBody(stub.name(),stub.type(),
                Modifier.PRIVATE|Modifier.STATIC, c->c.new_(failure).dup().ldc("Unlinked service "+edge)
                  .invokespecial(failure,"<init>",MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)V")).athrow()));
        }));
        return ClassFile.of(ClassFile.ConstantPoolSharingOption.NEW_POOL).transformClass(klass,next,edit);
    }

    private static String digest(byte[] bytes) {
        try {return "linear:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(java.security.NoSuchAlgorithmException e) {throw new AssertionError(e);}
    }
    private static boolean scalar(KernelExports.Type type) {
        return type.depth()==0 && type.raw()>=1 && type.raw()<=8 && (type.flags()&~1)==0;
    }
    private static boolean record(KernelExports.Type t) {
        return t.depth()==1 && t.raw()==9 && t.flags()==0 && !t.name().equals("CTask");
    }
    private static boolean eligible(KernelExports.Prototype fn,boolean constructor) {
        if((fn.flags()&0x3f00)!=0) return false;
        if(constructor) return record(fn.result()) && fn.args().stream().allMatch(t->scalar(t) ||
            (t.flags()&~1)==0 && t.depth()==1 &&
            (t.name().equals("U8i") && t.raw()==2 || t.name().equals("CTask") && t.raw()==9));
        return fn.result().carrier()==void.class && !fn.args().isEmpty() && record(fn.args().getFirst()) &&
            fn.args().stream().skip(1).allMatch(BoundedLinks::scalar);
    }

    // Initial cohort: record-producing allocators and their release
    // methods. Their ABIs are derived from the native compiler's type table.
    public static void main(String[] args) throws Exception {
        var root=Path.of(args[0]);
        var file=root.resolve("hcrt-auto.tsv");
        if(!Files.exists(file)) return;
        var source=new HashSet<String>();
        for(var line:Files.readAllLines(Path.of(args[1]))) source.add(line.split("\t",-1)[0]);
        for(var line:Files.readAllLines(Path.of(args[2]))) source.remove(line.split("\t",-1)[0]);
        var rows=Files.readAllLines(file,StandardCharsets.US_ASCII);
        var pending=new HashMap<String,Integer>();
        for(int i=1;i<rows.size();i++) {
            var f=rows.get(i).split("\t",-1);
            if(source.contains(f[0]) && Set.of("compiler-rejected","blocked-dependency").contains(f[2]))
                pending.put(f[0],i);
        }
        var enrolled=new TreeSet<String>();
        try(var files=Files.list(root)) {
            for(var path:files.filter(p->p.getFileName().toString().matches("HcrtCompiled[A-Za-z0-9_]+[.]class")).sorted().toList()) {
                var klass=ClassFile.of().parse(path);
                var owner=klass.thisClass().asInternalName();
                if(!path.getFileName().toString().equals(owner+".class")) throw new IllegalStateException("Wrong AIR owner");
                var records=new HashSet<String>();
                var release=new TreeMap<String,String>();
                var names=new TreeSet<String>();
                for(var method:klass.methods()) {
                    String name=method.methodName().stringValue();
                    if(!pending.containsKey(name) || !Modifier.isPublic(method.flags().flagsMask()) ||
                        !Modifier.isStatic(method.flags().flagsMask()) || method.code().isEmpty()) continue;
                    KernelExports.Prototype fn;
                    try {fn=KernelExports.signature(name);fn.defaults();}
                    catch(IllegalStateException absent) {continue;}
                    if(!method.methodType().stringValue().equals(fn.descriptor().descriptorString())) continue;
                    boolean constructor=eligible(fn,true);
                    if(!constructor && !eligible(fn,false)) continue;
                    boolean approved=true, alloc=false, free=false;
                    for(var item:method.code().orElseThrow()) if(item instanceof InvokeInstruction edge) {
                        alloc|=key(edge).equals(ALLOC);
                        free|=key(edge).equals(FREE);
                        if(route(owner,edge)==Route.UNAVAILABLE) approved=false;
                    }
                    if(!approved) continue;
                    if(constructor && alloc) {names.add(name);records.add(fn.result().name());}
                    else if(!constructor && free) release.put(name,fn.args().getFirst().name());
                }
                if(names.isEmpty()) continue;
                release.forEach((name,type)->{if(records.contains(type)) names.add(name);});
                String target="HcrtBounded_"+owner.substring("HcrtCompiled".length());
                var bytes=project(klass,target);
                var fingerprint=digest(bytes);
                Files.write(root.resolve(target+".class"),bytes);
                for(var name:names) {
                    if(!enrolled.add(name)) throw new IllegalStateException("Duplicate bounded AIR body "+name);
                    rows.set(pending.get(name),String.join("\t",name,target,"emitted",fingerprint));
                }
            }
        }
        Files.write(file,rows,StandardCharsets.US_ASCII);
        System.out.println("Bounded automatic AIR exports: "+enrolled);
    }

    static KernelExports.Target bind(ClassLoader loader,KernelExports.Prototype fn,String owner,String fingerprint)
            throws ReflectiveOperationException {
        if(!owner.matches("HcrtBounded_[A-Za-z0-9_]+") || !(eligible(fn,true)||eligible(fn,false)))
            throw new IllegalStateException("Invalid bounded export "+fn.name());
        try(var in=loader.getResourceAsStream(owner+".class")) {
            if(in==null || !fingerprint.equals(digest(in.readAllBytes())))
                throw new IllegalStateException("Invalid bounded AIR module "+owner);
        } catch(IOException e) {throw new IllegalStateException(e);}
        var body=MethodHandles.publicLookup().findStatic(Class.forName(owner,false,loader),fn.name(),fn.descriptor());
        var adapter=MethodHandles.lookup().findStatic(BoundedLinks.class,"invoke",
            MethodType.methodType(Object.class,MethodHandle.class,KernelExports.Prototype.class,Object[].class));
        return KernelExports.target(fn.name(),MethodHandles.insertArguments(adapter,0,body,fn)
            .asCollector(Object[].class,fn.args().size()).asType(fn.descriptor()));
    }
    private static Object invoke(MethodHandle body,KernelExports.Prototype fn,Object[] args) throws Throwable {
        return PromptHost.guestArena().call(body,fn,args);
    }
}
