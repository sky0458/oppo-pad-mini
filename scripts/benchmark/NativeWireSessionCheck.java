package io.github.externalvnc.repo.manager.rfb.codec;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.ard.ArdThousandsDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.ArdMvsDecoder;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.Deflater;

/** Real JNI, actual RFB rectangle framing, all negotiated pixel encodings and independent zlib histories. */
public final class NativeWireSessionCheck {
    private static final int W=1091,H=67,STRIDE=W*4;
    private static final long PIXEL=160L*1024*1024,CODEC=32L*1024*1024;
    private record Rect(RectangleHeader header, byte[] data) {}
    private static Rect rect(int encoding,int x,int y,int w,int h,byte[] data){
        return new Rect(new RectangleHeader(x,y,w,h,encoding),data);
    }
    private static void require(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static byte[] bytes(int n,int seed){
        byte[] out=new byte[n];new java.util.Random(seed).nextBytes(out);return out;
    }
    private static byte[] frame(byte[] payload)throws IOException{
        var out=new ByteArrayOutputStream();
        try(var d=new DataOutputStream(out)){d.writeInt(payload.length);d.write(payload);}
        return out.toByteArray();
    }
    private static byte[] compress(Deflater z,byte[] input)throws IOException{
        z.setInput(input);
        var out=new ByteArrayOutputStream();
        byte[] chunk=new byte[4096];
        int n;
        do {n=z.deflate(chunk,0,chunk.length,Deflater.SYNC_FLUSH);out.write(chunk,0,n);}
        while(n==chunk.length);
        require(z.needsInput(),"deflate input left");
        return frame(out.toByteArray());
    }
    private static byte[] wire(Rect... rects)throws IOException{
        var out=new ByteArrayOutputStream();
        try(var d=new DataOutputStream(out)){
            for(Rect r:rects){
                var h=r.header;
                d.writeShort(h.x());d.writeShort(h.y());d.writeShort(h.width());d.writeShort(h.height());
                d.writeInt(h.encodingId());d.write(r.data);
            }
        }
        return out.toByteArray();
    }
    private static DataInputStream input(byte[] wire){
        return new DataInputStream(new ByteArrayInputStream(wire));
    }
    private static byte[] zrlePixels(PixelFormat format,int w,int h,int seed)throws IOException{
        var out=new ByteArrayOutputStream();
        for(int y=0;y<h;y+=64){
            for(int x=0;x<w;x+=64){
                int tw=Math.min(64,w-x),th=Math.min(64,h-y);
                if(x==0){
                    out.write(0);out.write(bytes(tw*th*format.cpixelBytes(),seed+y));
                }else{
                    out.write(1);out.write(bytes(format.cpixelBytes(),seed+x+y));
                }
            }
        }
        return out.toByteArray();
    }
    private static long update(NativeWireSession nativeSession,EncodingRegistry java,DecodeContext context,
                               Rect... rects)throws Exception{
        try(var in=input(wire(rects))){
            long seq=nativeSession.readUpdate(in,rects.length,java::supports);
            require(in.available()==0,"trailing wire bytes");
            for(Rect r:rects){
                try(var payload=input(r.data)){
                    java.find(r.header.encodingId()).decode(payload,r.header,context);
                    require(payload.available()==0,"reference left payload");
                }
            }
            return seq;
        }
    }
    private static void apply(NativeFrameSession.Lease l,ByteBuffer output,int[] expected){
        require(l!=null,"missing lease");
        try(l){
            require(l.apply(output,STRIDE)>=0,"apply");
            int[] actual=new int[W*H];
            output.asIntBuffer().get(actual);
            if(!Arrays.equals(actual,expected)){
                int i=Arrays.mismatch(actual,expected);
                throw new AssertionError("pixel "+i+" expected="+Integer.toHexString(expected[i])+" actual="+Integer.toHexString(actual[i]));
            }
            require(l.finish(true),"ack");
        }
    }
    private static void check(PixelFormat format)throws Exception{
        int bpp=format.bytesPerPixel();
        long required=NativeWireSession.requiredBytes(W,H,64,64,STRIDE);
        require(required>0&&required<PIXEL,"budget");
        require(NativeWireSession.open(1,1,1,W,H,64,64,STRIDE,required-1,CODEC,format,true)==null,"budget rejection");
        Deflater zlib=new Deflater(),zrle=new Deflater(),thousands=new Deflater();
        try(var nativeSession=NativeWireSession.open(1,1,1,W,H,64,64,STRIDE,required,CODEC,format,true);
            var java=new EncodingRegistry()){
            require(nativeSession!=null,"open");
            java.register(new RawDecoder());java.register(new ZlibDecoder(n->false));
            java.register(new ZrleDecoder());java.register(new ArdThousandsDecoder());
            java.register(new CopyRectDecoder());java.register(new ArdMvsDecoder());
            FramebufferState fb=new FramebufferState();fb.resize(W,H);
            var context=new DecodeContext(format,fb,System::nanoTime,true);
            ByteBuffer output=ByteBuffer.allocateDirect(STRIDE*H).order(ByteOrder.nativeOrder());
            long seq=update(nativeSession,java,context,rect(EncodingId.RAW,0,0,W,32,bytes(W*32*bpp,1)));
            require(seq==0&&!fb.isComplete()&&nativeSession.acquire(1)==null,"partial baseline published");
            seq=update(nativeSession,java,context,rect(EncodingId.ZLIB,0,32,W,H-32,compress(zlib,bytes(W*(H-32)*bpp,2))));
            require(seq==2&&fb.isComplete(),"complete baseline");
            apply(nativeSession.acquire(1),output,fb.pixels());
            var old=nativeSession.acquire(1);
            int[] previous=fb.pixels().clone();
            seq=update(nativeSession,java,context,
                    rect(EncodingId.RAW,2,1,7,3,bytes(7*3*bpp,3)),
                    rect(EncodingId.ZRLE,0,0,W,H,compress(zrle,zrlePixels(format,W,H,4))),
                    rect(EncodingId.ARD_THOUSANDS,50,0,31,17,compress(thousands,bytes(31*17*2,5))),
                    rect(EncodingId.ZLIB,0,40,W,27,compress(zlib,bytes(W*27*bpp,6))),
                    rect(EncodingId.COPY_RECT,101,10,23,8,new byte[]{0,100,0,9}),
                    rect(EncodingId.ARD_MVS,0,0,32,16,frame(HexFormat.of().parseHex("000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4"))));
            require(seq==3,"mixed update");
            apply(old,output,previous);
            apply(nativeSession.acquire(1),output,fb.pixels());
            seq=update(nativeSession,java,context,
                    rect(EncodingId.ARD_THOUSANDS,80,0,23,16,compress(thousands,bytes(23*16*2,7))),
                    rect(EncodingId.ZRLE,32,17,1059,1,compress(zrle,zrlePixels(format,1059,1,8))),
                    rect(EncodingId.ARD_MVS,0,0,32,16,frame(HexFormat.of().parseHex("01141400050d6008b38aff97a474c4f092d4d36bb398"))));
            require(seq==4,"persistent mixed update");
            apply(nativeSession.acquire(1),output,fb.pixels());
            try(var truncated=input(wire(rect(EncodingId.RAW,1,1,1,1,bytes(bpp,9)),
                    rect(EncodingId.ZLIB,1,1,8,8,new byte[]{0,0,0,100,1,2})))){
                try{nativeSession.readUpdate(truncated,2,java::supports);throw new AssertionError("truncated accepted");}
                catch(IOException expected){/* whole transaction must be retired */}
            }
            var last=nativeSession.acquire(1);
            require(last.sequence()==4,"failed update was published");
            apply(last,output,fb.pixels());
        }finally{zlib.end();zrle.end();thousands.end();}
    }
    private static void evidence()throws Exception{
        try(var s=NativeWireSession.open(1,2,2,32,16,16,16,128,PIXEL,CODEC,PixelFormat.RGB888_LE,true)){
            require(s!=null,"evidence session");
            s.beginUpdate();
            byte[] quant=new byte[129];Arrays.fill(quant,(byte)1);quant[0]=2;
            var q=s.readRectangle(input(frame(quant)),new RectangleHeader(0,0,0,0,EncodingId.ARD_MVS),id->true);
            require(q.effect()==DecodeEffect.STATE_UPDATE&&q.affectedPixels()==0,"quant evidence");
            var r=s.readRectangle(input(bytes(32*16*4,42)),new RectangleHeader(0,0,32,16,EncodingId.RAW),id->true);
            require(r.effect()==DecodeEffect.PIXEL_UPDATE&&r.affectedPixels()==512,"raw evidence");
            var u=s.finishUpdate();
            require(u.publishable()&&u.sequence()==1&&u.affectedPixels()==512,"first baseline evidence");
            s.beginUpdate();
            q=s.readRectangle(input(frame(quant)),new RectangleHeader(0,0,0,0,EncodingId.ARD_MVS),id->true);
            require(q.effect()==DecodeEffect.STATE_UPDATE,"state-only update");
            u=s.finishUpdate();
            require(u.sequence()==2&&!u.publishable()&&u.affectedPixels()==0,"state-only is not a visual update");
            s.beginUpdate();
            s.readRectangle(input(bytes(4,43)),new RectangleHeader(0,0,1,1,EncodingId.RAW),id->true);
            s.abortUpdate(); // control-plane metadata failed after a successful pixel rectangle.
            try(var lease=s.acquire(1)){require(lease.sequence()==2,"metadata failure published");}
        }
    }
    private static void publication() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong(100);
        var events = new java.util.ArrayList<String>();
        var observer = new DecodeProgressObserver() {
            @Override public void onRectangleStart(int id,int w,int h,long total,long now){events.add("start:"+total);}
            @Override public void onPayloadConsumed(long n,long now){events.add("read:"+n);}
            @Override public void onPayloadCompleted(long now){events.add("complete");}
            @Override public void onDecodeProgress(long bytes,long units,long now){events.add("decode:"+units);}
            @Override public void onRectangleEnd(){events.add("end");}
        };
        try(var s=NativeWireSession.open(1,3,3,32,16,16,16,128,PIXEL,CODEC,PixelFormat.RGB888_LE,true,
                clock::incrementAndGet,observer)){
            require(s!=null,"publication session");
            require(s.acquirePublished(1)==null,"unseeded publication");
            s.beginUpdate();
            s.readRectangle(input(bytes(32*16*4,44)),new RectangleHeader(0,0,32,16,EncodingId.RAW),id->true);
            require(s.acquirePublished(1)==null,"uncommitted pixels published");
            var first=s.finishUpdate();
            try(var held=s.acquirePublished(1)){
                require(held!=null && held.lease().sequence()==first.sequence(),"publication identity");
                require(held.publication().decodedAtNs()>100 &&
                        held.publication().committedAtNs()>held.publication().decodedAtNs(),"reader timestamp evidence");
                events.clear();
                s.beginUpdate();
                byte[] quant=new byte[129];Arrays.fill(quant,(byte)1);quant[0]=2;
                s.readRectangle(input(frame(quant)),new RectangleHeader(0,0,0,0,EncodingId.ARD_MVS),id->true);
                var second=s.finishUpdate();
                require(second.sequence()>first.sequence()&&!second.publishable(),"state-only commit");
                require(held.publication().outcome().equals(first),"held publication changed");
                require(events.equals(java.util.List.of("start:129","read:129","complete","decode:0","end")),
                        "MVS progress sequence: "+events);
            }
            try(var latest=s.acquirePublished(1)){
                require(latest!=null&&latest.lease().sequence()==2&&latest.publication().decodedAtNs()==0,
                        "state-only metadata not bound to latest lease");
            }
            s.beginUpdate();
            try{
                s.readRectangle(input(frame(new byte[]{2})),new RectangleHeader(0,0,0,0,EncodingId.ARD_MVS),id->true);
                throw new AssertionError("invalid MVS packet accepted");
            }catch(DecodeException expected){require(expected.encodingId()==EncodingId.ARD_MVS,"structured failure");}
            try(var latest=s.acquirePublished(1)){
                require(latest!=null&&latest.lease().sequence()==2,"failed commit replaced publication");
            }
        }
    }
    private static void resize() throws Exception {
        int w=32,h=16;
        Deflater stream=new Deflater();
        try(var s=NativeWireSession.open(1,4,1,w,h,16,16,w*4,PIXEL,CODEC,PixelFormat.RGB888_LE,true)){
            require(s!=null,"resize session");
            s.beginUpdate();
            s.readRectangle(input(compress(stream,bytes(w*h*4,83))),new RectangleHeader(0,0,w,h,EncodingId.ZLIB),id->true);
            require(s.finishUpdate().sequence()==1,"initial resize seed");
            var old=s.acquirePublished(1);
            require(old!=null,"old lease");
            // Release from a distinct thread while the reader waits. No allocation until release.
            var release=new Thread(()->{try{Thread.sleep(20);}catch(InterruptedException e){Thread.currentThread().interrupt();}finally{old.close();}});
            release.start();
            s.beginUpdate();
            s.readRectangle(input(bytes(4,84)),new RectangleHeader(0,0,1,1,EncodingId.RAW),id->true);
            s.resize(2,16,16,64);
            release.join();
            require(s.acquirePublished(1)==null,"old geometry published");
            byte[] next=bytes(16*16*4,85);
            s.readRectangle(input(compress(stream,next)),new RectangleHeader(0,0,16,16,EncodingId.ZLIB),id->true);
            require(s.finishUpdate().sequence()==1,"new geometry seed");
            try(var lease=s.acquirePublished(2)){
                require(lease!=null,"resized lease");
                var out=ByteBuffer.allocateDirect(16*16*4).order(ByteOrder.nativeOrder());
                require(lease.lease().apply(out,64)==16*16*4,"new output full apply");
                require(lease.lease().finish(true),"new output ack");
            }
        }finally{stream.end();}
    }
    private static void codecSelection() throws Exception {
        String key="externalvnc.nativeCodec",saved=System.getProperty(key);
        try{
            System.clearProperty(key);
            try(var s=NativeWireSession.open(1,5,1,32,16,64,32,128,PIXEL,CODEC,PixelFormat.RGB888_LE,true,
                    System::nanoTime,DecodeProgressObserver.NONE,true)){
                require(s!=null&&s.codecPolicy().equals("TUNED_HASHED"),"actual default policy");
                System.setProperty(key,"REFERENCE");
                require(s.codecPolicy().equals("TUNED_HASHED"),"active codec changed with property");
                s.beginUpdate();
                s.readRectangle(input(bytes(32*16*4,91)),new RectangleHeader(0,0,32,16,EncodingId.RAW),id->true);
                require(s.finishUpdate().sequence()==1,"hashed seed");
                s.beginUpdate();s.resize(2,16,16,64);
                require(s.codecPolicy().equals("TUNED_HASHED"),"codec changed on resize");
                s.readRectangle(input(bytes(16*16*4,92)),new RectangleHeader(0,0,16,16,EncodingId.RAW),id->true);
                require(s.finishUpdate().sequence()==1,"hashed resized seed");
            }
            try(var s=NativeWireSession.open(1,6,1,32,16,64,32,128,PIXEL,CODEC,PixelFormat.RGB888_LE,true)){
                require(s!=null&&s.codecPolicy().equals("REFERENCE"),"new transport rollback");
            }
            System.setProperty(key,"INVALID_CODEC");
            require(NativeWireSession.open(1,7,1,32,16,64,32,128,PIXEL,CODEC,PixelFormat.RGB888_LE,true)==null,
                    "unknown codec accepted");
        }finally{if(saved==null)System.clearProperty(key);else System.setProperty(key,saved);}
    }
    public static void main(String[] args)throws Exception{
        codecSelection();
        check(PixelFormat.RGB565_LE);check(PixelFormat.RGB888_LE);evidence();publication();resize();
        System.out.println("PASS mixed RFB wire JNI: six encodings, separate streams, >1024 ZRLE band, private baseline, held lease, failed transaction");
    }
}
