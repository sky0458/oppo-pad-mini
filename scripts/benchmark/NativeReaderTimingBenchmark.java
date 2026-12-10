import io.github.externalvnc.repo.manager.rfb.codec.*;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HexFormat;
import java.util.zip.CRC32;

/** Five alternating pairs through the real NativeWireSession, not a clock microbenchmark.
 * Synthetic small MVS rectangles on a 4K framebuffer; no network, Surface or device claim. */
public final class NativeReaderTimingBenchmark {
    private static final int W=3840,H=2160,STRIDE=W*4,WARM=8192,UPDATES=32768;
    private static final long PIXEL=160L*1024*1024,CODEC=32L*1024*1024;
    private static final byte[] FULL=framed("000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4");
    private static final byte[] PARTIAL=framed("01141400050d6008b38aff97a474c4f092d4d36bb398");
    private static byte[] framed(String hex) {
        byte[] payload=HexFormat.of().parseHex(hex);
        return ByteBuffer.allocate(payload.length+4).putInt(payload.length).put(payload).array();
    }
    private static void require(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private record Result(long cpu,long wall,long crc){}
    private static Result run(String scene,boolean enabled,byte[] baseline,ByteBuffer output)throws Exception {
        System.setProperty("externalvnc.readerTiming",Boolean.toString(enabled));
        try(var s=NativeWireSession.open(1,1,1,W,H,64,32,STRIDE,PIXEL,CODEC,PixelFormat.RGB888_LE,true,
                System::nanoTime,DecodeProgressObserver.NONE,true);
            var raw=new DataInputStream(new ByteArrayInputStream(baseline));
            var full=new DataInputStream(new ByteArrayInputStream(FULL));
            var partial=new DataInputStream(new ByteArrayInputStream(PARTIAL))){
            require(s!=null,"candidate budget");
            require(s.codecPolicy().equals(System.getProperty("externalvnc.nativeCodec","TUNED_HASHED")),"actual native codec policy");
            s.beginUpdate();
            s.readRectangle(raw,new RectangleHeader(0,0,W,H,EncodingId.RAW),id->id==EncodingId.RAW);
            require(s.finishUpdate().sequence()==1,"baseline");
            RectangleHeader[] headers=new RectangleHeader[WARM+UPDATES];
            for(int i=0;i<headers.length;i++){
                int n=i/2;
                int x=scene.equals("clustered")?((n%16)*32):((n*137)%(W/32)*32);
                int y=scene.equals("clustered")?(((n/16)%32)*16):((n*73)%(H/16)*16);
                headers[i]=new RectangleHeader(x,y,32,16,EncodingId.ARD_MVS);
            }
            var cpu=ManagementFactory.getThreadMXBean();
            require(cpu.isCurrentThreadCpuTimeSupported(),"CPU time unsupported");
            if(!cpu.isThreadCpuTimeEnabled())cpu.setThreadCpuTimeEnabled(true);
            for(int i=0;i<WARM;i++) update(s,headers[i],(i&1)==0?full:partial,i+2);
            long c=cpu.getCurrentThreadCpuTime(),w=System.nanoTime();
            for(int i=WARM;i<headers.length;i++) update(s,headers[i],(i&1)==0?full:partial,i+2);
            long elapsed=System.nanoTime()-w,consumed=cpu.getCurrentThreadCpuTime()-c;
            require(consumed>0&&elapsed>0,"invalid clocks");
            String sample=s.readerTimingSummary();
            require(sample.contains("readerTimingEnabled="+enabled),"timing mode");
            require(sample.contains("sampleStride=256"),"actual sample stride");
            require(sample.contains("decodeTiming="+(enabled?WARM+UPDATES:0)+"/"),"sample eligibility");
            if(enabled){
                String[] counts=sample.split("decodeTiming=",2)[1].split(" ",2)[0].split("/");
                long valid=Long.parseLong(counts[1]),invalid=Long.parseLong(counts[2]);
                require(valid>0&&valid+invalid==(WARM+UPDATES)/256,"completed sample count");
            }
            try(var lease=s.acquire(1)){
                require(lease!=null&&lease.apply(output,STRIDE)==W*H*4L,"final apply");
                require(lease.finish(true),"ack");
            }
            CRC32 crc=new CRC32();crc.update(output.duplicate().clear());
            return new Result(consumed,elapsed,crc.getValue());
        }
    }
    private static void update(NativeWireSession s,RectangleHeader h,DataInputStream in,int sequence)throws Exception{
        in.reset();s.beginUpdate();s.readRectangle(in,h,id->id==EncodingId.ARD_MVS);
        require(s.finishUpdate().sequence()==sequence,"transaction sequence");
    }
    private static Result codecRun(String scene,String codec,byte[] baseline,ByteBuffer output)throws Exception{
        System.setProperty("externalvnc.nativeCodec",codec);
        return run(scene,false,baseline,output);
    }
    private static void codecCompare(byte[] baseline,ByteBuffer output)throws Exception{
        System.out.println("scene,trial,candidate,codec,updates,thread_cpu_ns,wall_ns,crc32,correct,warmup_updates");
        for(String scene:new String[]{"clustered","fragmented"}){
            Result ref=codecRun(scene,"REFERENCE",baseline,output);
            for(String candidate:new String[]{"TUNED_DIRECT","TUNED_HASHED"}){
                require(codecRun(scene,candidate,baseline,output).crc==ref.crc,"warmup codec parity");
                for(int trial=1;trial<=5;trial++){
                    String[] order=trial%2==0?new String[]{candidate,"REFERENCE"}:new String[]{"REFERENCE",candidate};
                    for(String codec:order){
                        Result x=codecRun(scene,codec,baseline,output);
                        require(x.crc==ref.crc,"codec CRC mismatch");
                        System.out.printf(java.util.Locale.ROOT,"%s,%d,%s,%s,%d,%d,%d,%08x,PASS,%d%n",
                                scene,trial,candidate,codec,UPDATES,x.cpu,x.wall,x.crc,WARM);
                    }
                }
            }
        }
    }
    public static void main(String[] args)throws Exception{
        byte[] baseline=new byte[W*H*4];
        ByteBuffer output=ByteBuffer.allocateDirect(W*H*4).order(ByteOrder.nativeOrder());
        if(args.length>0&&args[0].equals("--codec")){
            codecCompare(baseline,output);return;
        }
        System.setProperty("externalvnc.nativeCodec","TUNED_HASHED");
        System.out.println("scene,trial,timing_enabled,updates,thread_cpu_ns,wall_ns,crc32,correct,sample_stride,warmup_updates");
        for(String scene:new String[]{"clustered","fragmented"}){
            Result warmOff=run(scene,false,baseline,output),warmOn=run(scene,true,baseline,output);
            require(warmOff.crc==warmOn.crc,"warmup pixel parity");
            double[] overhead=new double[5];
            for(int trial=1;trial<=5;trial++){
                Result[] pair=new Result[2];
                for(boolean on:new boolean[]{trial%2==0,trial%2!=0}){
                    Result result=run(scene,on,baseline,output);
                    require(result.crc==warmOff.crc,"paired CRC mismatch");
                    pair[on?1:0]=result;
                    System.out.printf(java.util.Locale.ROOT,"%s,%d,%b,%d,%d,%d,%08x,PASS,256,%d%n",
                            scene,trial,on,UPDATES,result.cpu,result.wall,result.crc,WARM);
                }
                overhead[trial-1]=100.0*(pair[1].cpu/(double)pair[0].cpu-1.0);
            }
            java.util.Arrays.sort(overhead);
            System.err.printf(java.util.Locale.ROOT,"reader timing %s CPU overhead median=%.2f%% range=%.2f..%.2f%% target=3%% %s%n",
                    scene,overhead[2],overhead[0],overhead[4],overhead[2]<=3?"PASS":"REVIEW");
        }
    }
}
