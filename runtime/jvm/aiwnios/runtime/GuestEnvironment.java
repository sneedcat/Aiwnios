package aiwnios.runtime;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Java platform instance for a running Aiwnios session.
 * The embedding scheduler owns guest memory and enters a task's scope around delivery
 * and dispatch; the host services are published once in the instance's symbol namespace.
 */
public final class GuestEnvironment implements AutoCloseable {
    private final GuestHostIO io;
    private final GuestDisplay display;
    private final ProgramLinker linker;
    private final ProgramLinker.Publication platform;

    private final Registry registry=new Registry();

    /** Read-only-boot registry cache. Updates stay in the guest environment
     * and cannot write the mounted source directory. */
    static final class Registry {
        private static final int CAPACITY=256, MAX_PAYLOAD=64*1024;
        private final LinkedHashMap<String,byte[]> entries=new LinkedHashMap<>();

        private static String key(String path) {
            if(path.isEmpty() || path.length()>255 || path.startsWith("/") || path.endsWith("/"))
                throw new IllegalArgumentException("Invalid HolyC registry branch");
            for(String part:path.split("/",-1)) if(part.isEmpty() || part.equals(".") || part.equals("..") ||
                part.chars().anyMatch(Character::isISOControl))
                    throw new IllegalArgumentException("Invalid HolyC registry branch");
            return path;
        }

        synchronized boolean defineDefault(String path,byte[] source) {
            String name=key(path);
            if(entries.keySet().stream().anyMatch(k->k.equals(name)||k.startsWith(name+"/"))) return true;
            if(source.length>MAX_PAYLOAD || entries.size()>=CAPACITY)
                throw new IllegalArgumentException("HolyC registry cache capacity exceeded");
            entries.put(name,source.clone());
            return false;
        }

        synchronized boolean write(String path,byte[] source) {
            String name=key(path);
            if(source.length>MAX_PAYLOAD)
                throw new IllegalArgumentException("HolyC registry value exceeds source budget");
            boolean existed=entries.keySet().stream().anyMatch(k->k.equals(name)||k.startsWith(name+"/"));
            if(!existed && entries.size()>=CAPACITY)
                throw new IllegalArgumentException("HolyC registry cache capacity exceeded");
            entries.keySet().removeIf(k->k.startsWith(name+"/"));
            entries.put(name,source.clone());
            return true;
        }

        synchronized byte[] source(String path) {
            String name=key(path);
            var buffer=new java.io.ByteArrayOutputStream();
            for(var item:entries.entrySet()) if(item.getKey().equals(name)||item.getKey().startsWith(name+"/")) {
                if(buffer.size()+item.getValue().length+1>MAX_PAYLOAD)
                    throw new IllegalArgumentException("HolyC registry branch exceeds source budget");
                buffer.writeBytes(item.getValue());
                buffer.write('\n');
            }
            return buffer.toByteArray();
        }
    }

    Registry registry() {return registry;}

    public GuestEnvironment(DataHeap memory,OutputStream console,int inputCapacity) {
        this(memory,InputStream.nullInputStream(),console,inputCapacity);
    }

    public GuestEnvironment(DataHeap memory,InputStream terminal,OutputStream console,int inputCapacity) {
        Objects.requireNonNull(memory);
        io=new GuestHostIO(terminal,console);
        display=new GuestDisplay(memory,inputCapacity);
        linker=new ProgramLinker();
        try {
            platform=linker.publish(new ProgramLinker.Definition("JvmPlatform",exports(),Map.of()));
        } catch(RuntimeException | Error failure) {
            linker.close();
            display.close();
            io.close();
            throw failure;
        }
    }

    public GuestHostIO io() { return io; }
    public GuestDisplay display() { return display; }
    public ProgramLinker linker() { return linker; }

    /** Guest scheduler or embedding host must already have entered the correct DataHeap. */
    public Scope enter(GuestHostIO.Task task) {
        var ioScope=io.enter(task);
        try { return new Scope(ioScope,display.enter()); }
        catch(RuntimeException | Error failure) {
            ioScope.close();
            throw failure;
        }
    }

    public record Scope(GuestHostIO.Scope io,GuestDisplay.Scope display) implements AutoCloseable {
        @Override public void close() {
            try { display.close(); } finally { io.close(); }
        }
    }

    public long token(String symbol) { return platform.exportToken(symbol); }

    private static void add(Map<String,ProgramLinker.Export> exports,String guest,Class<?> host,
                            String name,int arity,boolean returnsWord) {
        Class<?>[] params=new Class<?>[arity];
        Arrays.fill(params,long.class);
        try {
            var handle=MethodHandles.publicLookup().findStatic(host,name,
                MethodType.methodType(returnsWord?long.class:void.class,params));
            String signature="J".repeat(arity)+":J";
            exports.put(guest,returnsWord?new ProgramLinker.Code(handle,signature)
                :ProgramLinker.Code.guestVoid(handle,signature));
        } catch(ReflectiveOperationException failure) {
            throw new IllegalStateException("Missing Java host method for "+guest,failure);
        }
    }

    private static Map<String,ProgramLinker.Export> exports() {
        var table=new LinkedHashMap<String,ProgramLinker.Export>();
        Class<?> io=GuestHostIO.class,video=GuestDisplay.class;
        add(table,"PutS",io,"putS",1,false);
        add(table,"PutS2",io,"putS",1,false);
        add(table,"CmdLineGetStr",io,"cmdLineGetStr",1,true);
        add(table,"DbgPutS",io,"putS",1,false);
        add(table,"__GetTicksHP",io,"ticksMicros",0,true);
        add(table,"__GetTicks",io,"ticksMillis",0,true);
        add(table,"UnixNow",io,"unixNow",0,true);
        add(table,"VFsSetDrv",io,"setDrive",1,false);
        add(table,"VFsSetPwd",io,"setPwd",1,false);
        add(table,"VFsExists",io,"exists",1,true);
        add(table,"VFsIsDir",io,"isDir",1,true);
        add(table,"VFsFSize",io,"fileSize",1,true);
        add(table,"FSize",io,"fileSize",1,true);
        add(table,"FUnixTime",io,"fileUnixTime",1,true);
        add(table,"VFsDirMk",io,"mkdir",1,true);
        add(table,"VFsDir",io,"list",0,true);
        add(table,"VFsFRead",io,"read",2,true);
        add(table,"VFsFWrite",io,"write",3,true);
        add(table,"VFsFOpen",io,"open",2,true);
        add(table,"VFsFClose",io,"closeFile",1,false);
        add(table,"VFsFSeek",io,"seek",2,true);
        add(table,"VFsFBlkRead",io,"blockRead",4,true);
        add(table,"VFsFBlkWrite",io,"blockWrite",4,true);
        add(table,"VFsFTrunc",io,"truncate",2,true);
        add(table,"VFsDel",io,"delete",1,true);
        add(table,"DrawWindowNew",video,"drawWindowNew",0,false);
        add(table,"UpdateScreen",video,"updateScreen",4,false);
        add(table,"ScreenUpdateInProgress",video,"screenUpdateInProgress",0,true);
        add(table,"__GrPaletteColorSet",video,"paletteColorSet",2,false);
        add(table,"SetKBCallback",video,"setKeyboardCallback",1,false);
        add(table,"SetMSCallback",video,"setMouseCallback",1,false);
        add(table,"AIWNIOS_SetCaptureMouse",video,"setCaptureMouse",1,false);
        return table;
    }

    /** Close only after any scoped guest work or desktop frontend has stopped. */
    @Override public void close() {
        display.close();
        platform.close();
        linker.close();
        io.close();
    }
}
