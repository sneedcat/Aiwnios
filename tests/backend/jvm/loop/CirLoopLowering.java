package aiwnios.runtime;

import air.runtime.AirWordClass;
import java.lang.invoke.MethodHandle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;

import static air.runtime.AirWordClass.Op.*;

final class CirLoopLowering {
    private static final AirWordClass.Op[] OPS={
        IMM,NEG,BNOT,ZERO,ADD,SUB,MUL,SDIV,SMOD,AND,OR,XOR,SHL,SAR,EQ,NE,SLT,SLE,SGT,SGE
    };
    private record Pending(List<AirWordClass.Value> code, AirWordClass.Exit exit, int value, long label) {}
    private record Operand(int value,int var,int symbol,int memory) {
        Operand(int value,int var,int symbol) {this(value,var,symbol,0);}
    }
    private static int add(ArrayList<AirWordClass.Value> out, AirWordClass.Op op,int a,int b,long imm) {
        int i=out.size();
        out.add(new AirWordClass.Value(op,a,b,imm));
        return i;
    }
    private static int load(ArrayList<AirWordClass.Value> out,Operand v) {
        if(v.symbol()>=0) throw new UnsupportedOperationException("Function value outside a direct call");
        if(v.memory()!=0) return add(out,LOAD,v.value(),0,v.memory());
        return v.var()<0?v.value():add(out,VGET,0,0,v.var());
    }
    static AirWordClass.Function lower(String name,int argc,List<Long> variables,
                                       long cc,long count,MethodHandle opCode,MethodHandle node,
                                       MethodHandle control,MethodHandle detail)
            throws Throwable {
        var ops=new HashMap<Long,AirWordClass.Op>();
        for(int i=0;i<OPS.length;i++) ops.put((long)opCode.invokeExact((long)i),OPS[i]);
        long label=(long)control.invokeExact(0L), jump=(long)control.invokeExact(1L),
             branch=(long)control.invokeExact(2L), ret=(long)control.invokeExact(3L),
             base=(long)control.invokeExact(4L), set=(long)control.invokeExact(5L),
             deref=(long)control.invokeExact(6L), call=(long)control.invokeExact(7L);
        var compound=new HashMap<Long,AirWordClass.Op>();
        compound.put((long)control.invokeExact(8L),ADD);
        compound.put((long)control.invokeExact(9L),SUB);
        compound.put((long)control.invokeExact(10L),MUL);
        var update=new HashMap<Long,AirWordClass.Op>();
        update.put((long)control.invokeExact(11L),ADD);
        update.put((long)control.invokeExact(12L),ADD);
        update.put((long)control.invokeExact(13L),SUB);
        update.put((long)control.invokeExact(14L),SUB);
        var labels=new HashMap<Long,Integer>();
        var expr=new ArrayDeque<Operand>();
        var pending=new ArrayList<Pending>();
        var values=new ArrayList<AirWordClass.Value>();
        var calls=new ArrayList<AirWordClass.Call>();
        // Copy user arguments into their mutable virtual variables.
        for(int i=0;i<argc;i++) add(values,VSET,add(values,ARG,0,0,i),0,i);
        for(long i=1;i<=count;i++) {
            long op=(long)node.invokeExact(cc,i,0L);
            long bits=(long)node.invokeExact(cc,i,1L);
            if(op==label) {
                if(!values.isEmpty()) pending.add(new Pending(values,AirWordClass.Exit.JUMP,0,bits));
                if(labels.put(bits,pending.size())!=null) throw new IllegalArgumentException("duplicate CIR label");
                values=new ArrayList<>();
                expr.clear();
            } else if(op==jump || op==branch || op==ret) {
                int value=op==jump?0:load(values,expr.pop());
                var exit=op==jump?AirWordClass.Exit.JUMP:op==branch?AirWordClass.Exit.JNZ:AirWordClass.Exit.RET;
                pending.add(new Pending(values,exit,value,bits));
                values=new ArrayList<>();
                expr.clear();
            } else if(op==base) {
                long local=(long)detail.invokeExact(cc,i,3L);
                int var=variables.indexOf(local);
                if(var<0 || (long)detail.invokeExact(cc,i,4L)==0)
                    throw new UnsupportedOperationException("Unsupported frame-backed CIR local");
                expr.push(new Operand(-1,var,-1));
            } else if(op==deref) {
                int width=Math.toIntExact((long)detail.invokeExact(cc,i,7L));
                if(width==0 || bits!=0) throw new UnsupportedOperationException("Unsupported CIR memory shape");
                expr.push(new Operand(load(values,expr.pop()),-1,-1,width));
            } else if(op==set || compound.containsKey(op)) {
                if(expr.size()!=2)
                    throw new UnsupportedOperationException("Only a complete assignment statement is bound");
                int value=load(values,expr.pop());
                var target=expr.pop();
                int variable=target.var();
                if(variable<0 && target.memory()==0) throw new UnsupportedOperationException("CIR assignment needs a virtual variable");
                if(op!=set) value=add(values,compound.get(op),load(values,target),value,0);
                if(target.memory()!=0) add(values,STORE,target.value(),value,target.memory());
                else add(values,VSET,value,0,variable);
            } else if(update.containsKey(op)) {
                if(expr.size()!=1 || bits!=1)
                    throw new UnsupportedOperationException("Only a complete word increment/decrement is bound");
                var target=expr.pop();
                if(target.var()<0) throw new UnsupportedOperationException("CIR update needs a virtual variable");
                int old=load(values,target), one=add(values,IMM,0,0,1);
                add(values,VSET,add(values,update.get(op),old,one,0),0,target.var());
            } else if(op==call) {
                int n=Math.toIntExact((long)detail.invokeExact(cc,i,6L));
                if(n<0 || n>16 || expr.size()<n+1)
                    throw new UnsupportedOperationException("Unsupported CIR call arity");
                Operand[] args=new Operand[n];
                for(int j=n-1;j>=0;j--) args[j]=expr.pop();
                int target=expr.pop().symbol();
                if(target<0) throw new UnsupportedOperationException("Only a bound direct call is supported");
                var inputs=new ArrayList<Integer>();
                for(Operand arg:args) inputs.add(load(values,arg));
                expr.push(new Operand(add(values,CALL,0,0,calls.size()),-1,-1));
                calls.add(new AirWordClass.Call(target,inputs));
            } else {
                AirWordClass.Op air=ops.get(op);
                if(air==null) throw new UnsupportedOperationException("Unsupported word CIR opcode: "+op);
                int a=0,b=0;
                switch(air) {
                case IMM -> {
                    long meta=(long)detail.invokeExact(cc,i,6L);
                    if(meta==0x4B43414CL) { // HolyC KCAL: this is a bound function reference.
                        if(bits<=0 || bits>24) throw new IllegalArgumentException("Invalid function slot");
                        expr.push(new Operand(-1,-1,(int)bits-1));
                        continue;
                    }
                }
                case NEG,BNOT,ZERO -> a=load(values,expr.pop());
                default -> {
                    var r=expr.pop(); var l=expr.pop();
                    a=load(values,l); b=load(values,r);
                    if(CirWordLowering.relational(air) && CirWordLowering.relational(values.get(a).op()))
                        throw new UnsupportedOperationException("Chained HolyC comparisons need CIR chain lowering");
                }
                }
                expr.push(new Operand(add(values,air,a,b,bits),-1,-1));
            }
        }
        if(!values.isEmpty()) throw new UnsupportedOperationException("unterminated CIR block");
        var blocks=new ArrayList<AirWordClass.Block>();
        for(int i=0;i<pending.size();i++) {
            Pending p=pending.get(i);
            int target=0;
            if(p.exit()!=AirWordClass.Exit.RET) {
                Integer t=labels.get(p.label());
                if(t==null) throw new IllegalArgumentException("unknown CIR label");
                target=t;
            }
            blocks.add(new AirWordClass.Block(p.code(),p.exit(),p.value(),target,i+1));
        }
        verifyInitialized(blocks,variables.size());
        return new AirWordClass.Function(name,argc,variables.size(),blocks,calls);
    }
    /** A local must have been set along every reachable path before its read.
     * AIR variables start at zero but an uninitialized HolyC local doesn't. */
    private static void verifyInitialized(List<AirWordClass.Block> blocks,int variables) {
        if(blocks.isEmpty()) throw new IllegalArgumentException("Empty CIR control flow");
        var in=new BitSet[blocks.size()];
        var work=new ArrayDeque<Integer>();
        in[0]=new BitSet(variables);
        work.push(0);
        while(!work.isEmpty()) {
            int id=work.pop();
            var out=(BitSet)in[id].clone();
            var block=blocks.get(id);
            for(var v:block.code()) if(v.op()==VSET) out.set(Math.toIntExact(v.imm()));
            switch(block.exit()) {
            case RET -> {}
            case JUMP -> join(block.target(),out,in,work);
            case JZ,JNZ -> {
                join(block.target(),out,in,work);
                join(block.other(),out,in,work);
            }
            }
        }
        for(int i=0;i<blocks.size();i++) if(in[i]!=null) {
            var set=(BitSet)in[i].clone();
            for(var v:blocks.get(i).code()) {
                if(v.op()==VSET) set.set(Math.toIntExact(v.imm()));
                if(v.op()==VGET && !set.get(Math.toIntExact(v.imm())))
                    throw new UnsupportedOperationException("Read of potentially uninitialized HolyC local");
            }
        }
    }

    private static void join(int next,BitSet out,BitSet[] in,ArrayDeque<Integer> work) {
        if(next<0 || next>=in.length) throw new IllegalArgumentException("Reachable fallthrough without return");
        var updated=(BitSet)out.clone();
        if(in[next]!=null) updated.and(in[next]);
        if(!updated.equals(in[next])) {
            in[next]=updated;
            work.push(next);
        }
    }

}
