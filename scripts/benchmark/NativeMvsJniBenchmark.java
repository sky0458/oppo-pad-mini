import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.DecodeContext;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.NativeFrameSession;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.RectangleHeader;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.ArdMvsDecoder;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32;

/** Same legal 4K MVS packets, frozen Java reference vs native JNI + commit + direct output.
 * This measures host packet/ownership costs, not Android Bitmap timing or live network FPS.
 */
public final class NativeMvsJniBenchmark {
    private static final int W=3840,H=2160,TILES=(W/8)*(H/8),STRIDE=W*4;
    private static final int WARM=6,UPDATES=30;
    private static final long PIXEL=160L*1024*1024,CODEC=40L*1024*1024;
    private static final RectangleHeader HEADER=new RectangleHeader(0,0,W,H,EncodingId.ARD_MVS);
    private record Trace(byte[] full,byte[][] updates){
        byte[] packet(int i){return updates[i%updates.length];}
    }
    private record Result(long crc,double full,double p50,double p95,double apply,long delivered,long reserved){}
    private static Trace trace(String scene)throws Exception{
        byte[] full=MvsBenchmark.framedFull(TILES);
        byte[][] p=new byte[12][];
        for(int i=0;i<p.length;i++){
            int phase=i;
            if(scene.equals("fragmented")){
                p[i]=MvsBenchmark.framedPartial(TILES,tile->{
                    int hash=tile*0x9e3779b9+(phase/2)*0x61c88647;
                    return ((hash^(hash>>>13))&1023)<10+phase;
                },(i&1)==0);
            }else p[i]=MvsBenchmark.framedPartial(TILES,scene.equals("dense")?100:1,(i&1)==0);
        }
        return new Trace(full,p);
    }
    private static double q(long[] ns,int percent){
        Arrays.sort(ns);return ns[(ns.length*percent+99)/100-1]/1e6;
    }
    private static long checksum(int[] pixels){
        CRC32 crc=new CRC32();
        for(int p:pixels){crc.update(p>>>24);crc.update(p>>>16);crc.update(p>>>8);crc.update(p);}
        return crc.getValue();
    }
    private static long checksum(ByteBuffer output){
        CRC32 crc=new CRC32();var pixels=output.asIntBuffer();
        while(pixels.hasRemaining()){int p=pixels.get();crc.update(p>>>24);crc.update(p>>>16);crc.update(p>>>8);crc.update(p);}
        return crc.getValue();
    }
    private static void decode(ArdMvsDecoder decoder,DecodeContext context,byte[] packet)throws Exception{
        try(var in=new DataInputStream(new ByteArrayInputStream(packet))){
            decoder.decode(in,HEADER,context);
        }
    }
    private static Result javaRun(Trace trace)throws Exception{
        FramebufferState fb=new FramebufferState();fb.resize(W,H);
        DecodeContext context=new DecodeContext(PixelFormat.RGB888_LE,fb,System::nanoTime,true);
        long[] writer=new long[UPDATES];
        try(var decoder=new ArdMvsDecoder()){
            long start=System.nanoTime();decode(decoder,context,trace.full);
            double full=(System.nanoTime()-start)/1e6;
            for(int i=0;i<WARM+UPDATES;i++){
                start=System.nanoTime();decode(decoder,context,trace.packet(i));
                if(i>=WARM)writer[i-WARM]=System.nanoTime()-start;
            }
            if(!fb.isComplete())throw new AssertionError("Java incomplete");
            return new Result(checksum(fb.pixels()),full,q(writer,50),q(writer,95),0,0,0);
        }
    }
    /** Host-only CPU clock; used in both sides of the profile overhead pair. */
    private static final class ProfileMeasurement {
        final boolean enabled;
        final ThreadMXBean cpu=ManagementFactory.getThreadMXBean();
        final long[] stats=new long[40];
        long cpuNs,wallNs,packets;
        ProfileMeasurement(boolean enabled){
            this.enabled=enabled;
            if(!cpu.isCurrentThreadCpuTimeSupported())throw new AssertionError("host thread CPU clock unavailable");
            if(!cpu.isThreadCpuTimeEnabled())cpu.setThreadCpuTimeEnabled(true);
        }
        void packet(NativeFrameSession s,ByteBuffer input,int length){
            long cpuStart=cpu.getCurrentThreadCpuTime(),wallStart=System.nanoTime();
            s.mvs(0,0,W,H,input,length);
            long wallEnd=System.nanoTime(),cpuEnd=cpu.getCurrentThreadCpuTime();
            if(cpuStart<0||cpuEnd<cpuStart)throw new AssertionError("invalid CPU clock");
            cpuNs+=cpuEnd-cpuStart;wallNs+=wallEnd-wallStart;packets++;
        }
        void snapshot(NativeFrameSession s){
            if(!s.mvsProfileStats(stats)||stats[1]!=(enabled?1:0)
                    ||stats[7]!=(enabled?packets:0)||((stats[9]>0)!=enabled))
                throw new AssertionError("profile mode or samples mismatch");
        }
    }
    private static void decode(NativeFrameSession s,byte[] framed,ByteBuffer input,ProfileMeasurement measured){
        input.clear();input.put(framed,4,framed.length-4);
        s.begin();
        if(measured==null)s.mvs(0,0,W,H,input,framed.length-4);
        else measured.packet(s,input,framed.length-4);
        s.commit(true);
    }
    private static Result nativeRun(Trace trace,int tw,int th)throws Exception{
        return nativeRun(trace,tw,th,null);
    }
    private static Result nativeRun(Trace trace,int tw,int th,ProfileMeasurement measured)throws Exception{
        int max=trace.full.length;
        for(byte[] p:trace.updates)max=Math.max(max,p.length);
        ByteBuffer input=ByteBuffer.allocateDirect(max);
        ByteBuffer output=ByteBuffer.allocateDirect(STRIDE*H).order(ByteOrder.nativeOrder());
        long[] writer=new long[UPDATES],apply=new long[UPDATES/3];
        long bytes=0;
        long reserved=NativeFrameSession.requiredBytes(W,H,tw,th,STRIDE);
        try(var s=NativeFrameSession.open(1,1,1,W,H,tw,th,STRIDE,PIXEL,CODEC)){
            if(s==null)throw new AssertionError("Native admission failed: "+reserved);
            if(measured!=null&&!s.setMvsProfiling(measured.enabled))throw new AssertionError("profile toggle");
            long start=System.nanoTime();decode(s,trace.full,input,measured);
            double full=(System.nanoTime()-start)/1e6;
            // Establish output. Retain one lease across subsequent commits; then
            // apply that immutable version before acquiring the next latest one.
            try(var seed=s.acquire(1)){
                if(seed.apply(output,STRIDE)!=STRIDE*(long)H||!seed.finish(true))
                    throw new AssertionError("seed");
            }
            NativeFrameSession.Lease held=s.acquire(1);
            try{
                for(int i=0;i<WARM+UPDATES;i++){
                    start=System.nanoTime();decode(s,trace.packet(i),input,measured);
                    if(i>=WARM)writer[i-WARM]=System.nanoTime()-start;
                    if((i+1)%3==0){
                        start=System.nanoTime();
                        long copied=held.apply(output,STRIDE);
                        if(copied<0||!held.finish(true))throw new AssertionError("apply");
                        long duration=System.nanoTime()-start;
                        if(i>=WARM){apply[(i-WARM)/3]=duration;bytes+=copied;}
                        held=s.acquire(1);
                    }
                }
                long copied=held.apply(output,STRIDE);
                if(copied<0||!held.finish(true))throw new AssertionError("latest apply");
                if(measured!=null)measured.snapshot(s);
                return new Result(checksum(output),full,q(writer,50),q(writer,95),q(apply,95),bytes,reserved);
            }finally{held.close();}
        }
    }
    public static void main(String[] args)throws Exception{
        if(args[0].equals("--profile-compare")){
            profileCompare(Integer.parseInt(args[1]));return;
        }
        int trials=Integer.parseInt(args[0]);
        System.out.println("backend,tile,scene,trial,full_ms,writer_p50_ms,writer_p95_ms,apply_p95_ms,delivery_bytes,reserved_bytes,crc32,correct");
        for(String scene:new String[]{"sparse","fragmented","dense"}){
            Trace trace=trace(scene);
            // Warm up the frozen Java reference and one native path outside measurements.
            Result oracle=javaRun(trace);
            Result warm=nativeRun(trace,64,64);
            if(warm.crc!=oracle.crc)throw new AssertionError("warmup CRC "+scene+" "+warm.crc+" != "+oracle.crc);
            for(int trial=1;trial<=trials;trial++){
                Result reference=javaRun(trace);
                if(reference.crc!=oracle.crc)throw new AssertionError("unstable Java reference");
                print("JAVA_FROZEN","NA",scene,trial,reference);
                int[][] layouts={{32,32},{64,64},{128,32},{128,128}};
                for(int i=0;i<layouts.length;i++){
                    int[] tile=layouts[(trial%2==0)?layouts.length-1-i:i];
                    Result n=nativeRun(trace,tile[0],tile[1]);
                    if(n.crc!=oracle.crc)throw new AssertionError("native CRC "+scene+" "+n.crc+" != "+oracle.crc);
                    print("NATIVE_JNI",tile[0]+"x"+tile[1],scene,trial,n);
                }
            }
        }
    }
    private static void profileCompare(int trials)throws Exception{
        if(trials<5)throw new IllegalArgumentException("at least five paired trials");
        System.out.println("scene,trial,profile_enabled,packets,decode_cpu_ns,decode_wall_ns,selected_packets,selected_tiles,store_written_bytes,store_cow_bytes,crc32,correct");
        for(String scene:new String[]{"sparse","fragmented","dense"}){
            Trace trace=trace(scene);
            long oracle=javaRun(trace).crc;
            for(boolean enabled:new boolean[]{false,true}){
                Result warm=nativeRun(trace,64,64,new ProfileMeasurement(enabled));
                if(warm.crc!=oracle)throw new AssertionError("profile warmup CRC");
            }
            for(int trial=1;trial<=trials;trial++){
                boolean first=(trial%2==0);
                for(boolean enabled:new boolean[]{first,!first}){
                    var measurement=new ProfileMeasurement(enabled);
                    Result result=nativeRun(trace,64,64,measurement);
                    if(result.crc!=oracle)throw new AssertionError("profile pair CRC");
                    System.out.printf(Locale.ROOT,"%s,%d,%b,%d,%d,%d,%d,%d,%d,%d,%d,PASS%n",scene,trial,enabled,
                            measurement.packets,measurement.cpuNs,measurement.wallNs,measurement.stats[9],
                            measurement.stats[8],measurement.stats[4],measurement.stats[5],result.crc);
                }
            }
        }
    }
    private static void print(String backend,String tile,String scene,int trial,Result r){
        System.out.printf(Locale.ROOT,"%s,%s,%s,%d,%.3f,%.3f,%.3f,%.3f,%d,%d,%d,PASS%n",
                backend,tile,scene,trial,r.full,r.p50,r.p95,r.apply,r.delivered,r.reserved,r.crc);
    }
}
