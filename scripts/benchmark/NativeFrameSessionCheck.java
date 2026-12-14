package io.github.externalvnc.repo.manager.rfb.codec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HexFormat;

/** Real host JNI calls, not a mocked Java Native interface. */
public final class NativeFrameSessionCheck {
    private static final int W=32,H=16,STRIDE=W*4+16;
    private static final long PIXEL=160L*1024*1024,CODEC=32L*1024*1024;
    private static NativeFrameSession open(long transport,long budget){
        return NativeFrameSession.open(1,transport,transport,W,H,16,16,STRIDE,budget,CODEC);
    }
    private static void require(boolean ok,String reason){if(!ok)throw new AssertionError(reason);}
    private static ByteBuffer data(String hex){
        byte[] p=HexFormat.of().parseHex(hex);
        ByteBuffer b=ByteBuffer.allocateDirect(p.length);b.put(p);return b;
    }
    private static void packet(NativeFrameSession s,String hex){
        ByteBuffer b=data(hex);s.mvs(0,0,W,H,b,b.capacity());
    }
    private static ByteBuffer output(){
        ByteBuffer b=ByteBuffer.allocateDirect(STRIDE*H).order(ByteOrder.nativeOrder());
        for(int i=0;i<b.capacity();i+=4)b.putInt(i,0x12345678);
        return b;
    }
    private static int[] pixels(ByteBuffer b){
        int[] out=new int[W*H];
        for(int y=0;y<H;y++){
            for(int x=0;x<W;x++)out[y*W+x]=b.getInt(y*STRIDE+x*4);
            require(b.getInt(y*STRIDE+W*4)==0x12345678,"stride guard");
        }
        return out;
    }
    private static void incrementalBudgetAndResize() {
        int w=64,h=64;
        long old=NativeFrameSession.requiredBytes(w,h,64,32,0);
        long required=NativeFrameSession.requiredBytes(w,h,64,32,0,true);
        require(required>old,"incremental metadata charged");
        require(NativeFrameSession.open(9,9,1,w,h,64,32,0,required-1,CODEC,true)==null,"incremental over-budget rejected");
        try(var s=NativeFrameSession.open(9,9,1,w,h,64,32,0,required,CODEC,true)){
            require(s!=null,"incremental exact budget");
            long[] v=new long[16];
            require(s.storeStats(v)&&v[0]==1&&v[1]==1&&v[2]==64&&v[3]==32&&v[4]==2,"store extension");
            require(!s.storeStats(new long[15]),"short store stats");
            ByteBuffer raw=ByteBuffer.allocateDirect(w*h*4);
            s.begin();s.raw(0,0,w,h,4,raw,raw.capacity());require(s.commit(true)==1,"initial");
            try(var lease=s.acquire(1)){
                require(lease!=null,"initial lease");
                require(!s.tryResize(2,32,32,64,32,0,PIXEL),"held lease fences resize");
            }
            long next=NativeFrameSession.requiredBytes(32,32,64,32,0,true);
            require(s.tryResize(2,32,32,64,32,0,next),"incremental exact resize");
            require(s.storeStats(v)&&v[1]==1&&v[4]==1&&v[6]==0,"mode persists, geometry counters reset");
            require(s.acquire(1)==null,"resize private baseline");
        }
    }

    private static void commitDamageEvidence() {
        try(var s=open(71,PIXEL)){
            require(s!=null,"damage evidence session");
            ByteBuffer raw=ByteBuffer.allocateDirect(W*H*4);
            s.begin();s.raw(0,0,W,H,4,raw,raw.capacity());
            require((s.commitAutoDamage()>>>1)==1,"damage baseline");
            s.begin();s.raw(0,0,W,H,4,raw,raw.capacity());
            require(s.commitAutoDamage()==4,"unchanged exact commit");
            raw.put(0,(byte)0x7f);
            s.begin();s.raw(0,0,W,H,4,raw,raw.capacity());
            require(s.commitAutoDamage()==7,"changed exact commit");
            s.begin();s.raw(0,0,W,H,4,raw,raw.capacity());
            require(s.commitAutoDamage()==8,"unchanged after change");
        }
    }

    public static void main(String[] args)throws Exception{
        commitDamageEvidence();
        long cpu = NativeFrameSession.threadCpuNanos();
        require(cpu >= 0 && NativeFrameSession.threadCpuNanos() >= cpu, "thread CPU clock capability");
        incrementalBudgetAndResize();
        long required=NativeFrameSession.requiredBytes(W,H,16,16,STRIDE);
        require(required>0,"reservation");
        require(open(1,required-1)==null,"over-budget");
        try(var s=open(1,PIXEL)){
            require(s!=null,"create");
            long[] stats=new long[32];
            require(s.mvsStats(stats)&&stats[0]==1&&stats[16]==0,"initial stats schema");
            require(!s.mvsStats(new long[31]),"short stats buffer");
            long[] profile=new long[40];
            require(s.mvsProfileStats(profile)&&profile[0]==1&&profile[1]==0&&profile[4]==0,"initial profile");
            require(!s.mvsProfileStats(new long[39]),"short profile rejected");
            require(s.setMvsProfiling(true),"enable profile");
            require(open(2,PIXEL)==null,"exclusive owner");
            require(s.acquire(1)==null,"no baseline");
            s.begin();
            packet(s,"000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4");
            require(s.commit(true)==1,"full");
            var old=s.acquire(1);
            require(old!=null&&old.sequence()==1,"old lease");
            require(s.acquire(1)==null,"single lease");
            // A real separate reader thread may continue while an old lease exists.
            Thread writer=new Thread(()->{
                s.begin();
                packet(s,"01141400050d6008b38aff97a474c4f092d4d36bb398");
                require(s.commit(true)==2,"partial");
                s.begin();
                packet(s,"010e13c00025c9014a1b5d9cc0");
                require(s.commit(true)==3,"partial cache");
            });
            var failure=new java.util.concurrent.atomic.AtomicReference<Throwable>();
            writer.setUncaughtExceptionHandler((t,e)->failure.set(e));
            writer.start();writer.join(5000);
            require(!writer.isAlive()&&failure.get()==null,"writer blocked or failed: "+failure.get());
            require(s.mvsStats(stats)&&stats[1]==1&&stats[2]==2&&stats[16]==3,"packet totals");
            require(stats[4]>=stats[5]&&stats[11]>0&&stats[15]>=stats[11],"tile/memory stats");
            require(stats[8]==stats[9]+stats[10]&&stats[18]==0,"cache and failure stats");
            require(s.mvsProfileStats(profile)&&profile[1]==1&&profile[4]>0&&profile[5]>0
                    &&profile[7]==3&&profile[9]==2&&profile[10]==1&&profile[13]==1,"sampled packets and actual traffic");
            long[] extended=new long[52];
            require(s.mvsProfileStats(extended)&&java.util.Arrays.equals(profile,0,40,extended,0,40),"legacy prefix");
            long[] blocks=new long[56];
            require(s.mvsProfileStats(blocks)&&java.util.Arrays.equals(extended,0,52,blocks,0,52)
                    &&blocks[52]==0&&blocks[53]==0&&blocks[54]==0&&blocks[55]==0,"block counter prefix");
            long[] overlap=new long[58];
            require(s.mvsProfileStats(overlap)&&java.util.Arrays.equals(blocks,0,56,overlap,0,56)
                    &&overlap[56]==0&&overlap[57]==0,"overlap counter prefix");
            require(!s.mvsProfileStats(new long[51])&&!s.mvsProfileStats(new long[53]),"exact lengths");
            for(int i=0;i<6;i++){
                long a=extended[40+i],b=extended[46+i];
                require(profile[22+i]==(i%3==2?Math.max(a,b):a+b),"stage aggregate");
            }
            require(profile[34]>0,"sampled pixel write");
            require(s.setMvsProfiling(false),"disable profile");
            ByteBuffer first=output();
            require(old.apply(first,STRIDE)==W*H*4L,"old full");
            int[] original=pixels(first);
            require(old.finish(true),"ack");
            ByteBuffer latest=first;
            try(var lease=s.acquire(1)){
                require(lease.sequence()==3,"latest sequence");
                require(lease.apply(latest,STRIDE)>0,"incremental");
                require(lease.finish(true),"ack latest");
            }
            require(!java.util.Arrays.equals(original,pixels(latest)),"changed pixels");
            ByteBuffer fresh=output();
            try(var l=s.acquire(2)){
                require(l.apply(fresh.asReadOnlyBuffer(),STRIDE)<0,"read-only destination");
                require(!l.finish(true),"cannot ack rejected apply");
            }
            try(var l=s.acquire(2)){
                require(l.apply(ByteBuffer.allocateDirect(4),STRIDE)<0,"short destination");
                require(!l.finish(true),"cannot ack short apply");
            }
            try(var l=s.acquire(2)){
                require(l.apply(fresh,STRIDE+4)<0,"unreserved stride");
                require(!l.finish(true),"cannot ack invalid stride");
            }
            // A previous successful apply must not authorize a later failed attempt.
            try(var l=s.acquire(2)){
                require(l.apply(fresh,STRIDE)==W*H*4L,"apply before rejected retry");
                require(l.apply(fresh.asReadOnlyBuffer(),STRIDE)<0,"rejected retry");
                require(!l.finish(true),"cannot ack after earlier success");
            }
            try(var l=s.acquire(2)){
                require(l.apply(fresh,STRIDE)==W*H*4L,"new output full");
                require(java.util.Arrays.equals(pixels(latest),pixels(fresh)),"reconstruction");
                require(l.finish(true),"new output ack");
            }
            // Host Bitmap JNI is deliberately unsupported. It must not acknowledge
            // an earlier successful direct-buffer application of the same lease.
            try(var l=s.acquire(3)){
                require(l.apply(fresh,STRIDE)==W*H*4L,"apply before invalid bitmap");
                require(l.applyBitmap(null,W,H)<0,"invalid bitmap");
                require(!l.finish(true),"cannot ack failed bitmap");
            }
            // Host Surface JNI must reject without acknowledging and must not
            // expose stale timing from another apply.
            try(var l=s.acquire(3)){
                require(l.applySurface(null,0,0,W,H)<0,"unsupported host surface");
                require(l.surfaceStage(0)==-1&&l.surfaceStage(6)==-1,"missing surface stages");
                require(!l.finish(true),"cannot ack failed surface");
            }
            s.begin();
            ByteBuffer raw=data("0000ff00");
            s.raw(0,0,1,1,4,raw,4);
            s.copyRect(0,0,1,0,1,1);
            require(s.commit(true)==4,"raw copy mixed");
            try(var l=s.acquire(2)){
                require(l.apply(fresh,STRIDE)>0,"raw apply");
                require(fresh.getInt(0)==0xffff0000&&fresh.getInt(4)==0xffff0000,"raw copy");
                // Fail to acknowledge: next lease must deliver again.
            }
            try(var l=s.acquire(2)){
                require(l.apply(fresh,STRIDE)>0,"retry unacknowledged");
                require(l.finish(true),"retry ack");
            }
            try(var l=s.acquire(2)){
                require(l.apply(fresh,STRIDE)==0,"no change");
                require(l.finish(true),"same ack");
            }
            s.begin();
            try{
                s.mvs(0,0,W,H,data("01"),1);
                throw new AssertionError("bad packet accepted");
            }catch(IllegalStateException expected){/* retired */}
            require(s.mvsStats(stats)&&stats[16]==4&&stats[18]==1,"retired decoder stats");
            require(s.mvsProfileStats(profile)&&profile[1]==0&&profile[7]==3&&profile[9]==2,"disabled profile unchanged");
            var retired=s.acquire(2);
            require(retired.sequence()==4,"bad packet unpublished");
            s.close();
            require(!s.mvsStats(stats),"closed stats rejected");
            require(!s.mvsProfileStats(profile),"closed profile rejected");
            require(open(2,PIXEL)==null,"retired lease keeps reservation");
            require(retired.apply(fresh,STRIDE)==0,"retired lease valid");
            retired.close();
        }
        try(var next=open(2,PIXEL)){
            require(next!=null,"reservation released");
            require(next.acquire(1)==null,"new transport unseeded");
        }
        System.out.println("PASS real JNI MVS/Raw/CopyRect, immutable lease, incremental apply, retry, bounds and retired-owner handoff");
    }
}
