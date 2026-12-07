/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Adapted from noVNC-ARD (ard/decoders/mvs-tables.js)
 * Repository: https://github.com/peetinc/noVNC-ARD
 * Commit: d699293635083c9e0c30c8f9480993865653772a
 * Original Copyright (c) 2026 Peet, Inc.
 * Modifications Copyright (c) 2026 Contributors to oppo-pad-mini
 */
package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import io.github.externalvnc.repo.manager.rfb.FramebufferState;
import io.github.externalvnc.repo.manager.rfb.codec.*;
import java.io.*;
import java.nio.file.*;
import java.util.HexFormat;

/** Reuses the existing noVNC-ARD golden sequences, comparing every packet, not only final CRC. */
public final class MvsPacketDifferential {
    private final PrintWriter input,expected;
    private FramebufferState fb;
    private DecodeContext ctx;
    private ArdMvsDecoder decoder;
    private MvsPacketDifferential(PrintWriter input,PrintWriter expected){this.input=input;this.expected=expected;}
    private void init(int w,int h,boolean seeded) throws DecodeException {
        if(decoder!=null)decoder.close();
        fb=new FramebufferState();fb.resize(w,h);if(seeded)fb.markValid(0,0,w,h);
        ctx=new DecodeContext(PixelFormat.RGB888_LE,fb,System::nanoTime,true);
        decoder=new ArdMvsDecoder();
        input.println("INIT "+w+" "+h+" "+(seeded?1:0));
    }
    private void packet(int x,int y,int w,int h,String hex)throws Exception{
        byte[] p=HexFormat.of().parseHex(hex);
        var wire=new ByteArrayOutputStream();
        var out=new DataOutputStream(wire);out.writeInt(p.length);out.write(p);
        var result=decoder.decode(new DataInputStream(new ByteArrayInputStream(wire.toByteArray())),
                new RectangleHeader(x,y,w,h,EncodingId.ARD_MVS),ctx);
        input.println("P "+x+" "+y+" "+w+" "+h+" "+hex);
        expected.print(result.tilesDecoded()+" "+result.tilesChanged());
        for(int pixel:fb.pixels())expected.print(" "+HexFormat.of().toHexDigits(pixel));
        expected.println();
    }
    private void cases()throws Exception{
        init(32,16,false);
        packet(0,0,32,16,"000f0600000c0413425536803214b6ab30cfc15664810dc630f09966e71812b964ccb3da27499a89b4");
        packet(0,0,32,16,"01141400050d6008b38aff97a474c4f092d4d36bb398");
        packet(0,0,32,16,"010e13c00025c9014a1b5d9cc0");
        packet(0,0,0,0,"020a0b0c0d0e0f101112131415161718191a0a0b0c0d0e0f101112131415161718191a0a0b0c0d0e0f"
                +"101112131415161718191a0a0b0c0d0e0f101112131415160c0d0e0f101112131415161718191a"
                +"1b1c1d1e1f2021220c0d0e0f101112131415161718191a1b1c1d1e1f2021220c0d0e0f10111213"
                +"1415161718191a1b1c1d");
        packet(0,0,32,16,"010e13c000200036bb3980");
        init(32,20,true);
        packet(5,3,20,12,"000f1900000b551240368009da2900c50da0");
        packet(5,3,20,12,"010e1341e958000681b5d9cc");
        decoder.close();
    }
    public static void main(String[] args)throws Exception{
        try(var input=new PrintWriter(Files.newBufferedWriter(Path.of(args[0])));
            var expected=new PrintWriter(Files.newBufferedWriter(Path.of(args[1])))){
            new MvsPacketDifferential(input,expected).cases();
        }
    }
}
