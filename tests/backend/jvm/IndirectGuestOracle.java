import air.runtime.NativeCalls;
import air.runtime.TaskContext;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

class IndirectGuestOracle {
    static void same(long x,long y) {
        if(x!=y) throw new AssertionError(x+" != "+y);
    }
    static void reject(Runnable r) {
        try { r.run(); } catch(IllegalArgumentException expected) { return; }
        throw new AssertionError("Unexpected successful target");
    }
    static double other(double x) { return x; }
    public static void main(String[] args) throws Exception {
        var lookup = MethodHandles.lookup();
        var type = MethodType.methodType(long.class,long.class);
        long stale;
        try (var a=NativeCalls.registerManaged(lookup.findStatic(GuestWork.class,"GuestWork",type),"J:J");
             var b=NativeCalls.registerManaged(lookup.findStatic(GuestOther.class,"GuestOther",type),"J:J");
             var bad=NativeCalls.registerManaged(lookup.findStatic(IndirectGuestOracle.class,"other",MethodType.methodType(double.class,double.class)),"D:D")) {
            stale=a.handle();
            for(long t=1;t<=8;t++) {
                try(var scope=TaskContext.enter(240,t*93,248,t*71)) {
                    for(long x=-256;x<256;x++) {
                        same(Dispatch.Dispatch(a.handle(),x),x*5-7+t*93);
                        same(Dispatch.Dispatch(b.handle(),x),x/3+t*71);
                    }
                }
            }
            reject(() -> Dispatch.Dispatch(25,2));
            reject(() -> Dispatch.Dispatch(bad.handle(),2));
        }
        reject(() -> Dispatch.Dispatch(stale,2));
        System.out.println("8192 dynamic indirect HolyC calls matched both compiled guest targets across eight task scopes.");
    }
}
