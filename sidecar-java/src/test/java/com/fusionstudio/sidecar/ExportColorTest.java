package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.ai.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ExportColorTest {
    @TempDir Path temp;
    private void run(List<String> command,String name) throws Exception {
        Path log=temp.resolve(name+".log");
        Process p=new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try { assertTrue(p.waitFor(20,TimeUnit.SECONDS));assertEquals(0,p.exitValue(),()->{
            try{return Files.readString(log);}catch(Exception e){return e.toString();}
        }); } finally {if(p.isAlive())p.destroyForcibly();}
    }
    @Test void videoToolboxOutputSignalsBt709YuvAndPreservesRgbColors() throws Exception {
        String ffmpeg="/opt/homebrew/bin/ffmpeg";
        assumeTrue(Files.isExecutable(Path.of(ffmpeg)));
        Path encoded=temp.resolve("color.mp4"),expected=temp.resolve("expected.rgb"),actual=temp.resolve("actual.rgb");
        String pattern="smptebars=size=128x64:rate=1:duration=1";
        run(List.of(ffmpeg,"-v","error","-y","-f","lavfi","-i",pattern,"-vf","format=gbrp", "-frames:v","1","-pix_fmt","rgb24","-f","rawvideo",expected.toString()),"expected");
        run(List.of(ffmpeg,"-v","error","-y","-f","lavfi","-i",pattern,"-filter_complex",Main.finishExportFilter("[0:v]format=gbrp[v]"),
                "-map","[v]","-frames:v","1","-c:v","hevc_videotoolbox","-b:v","8M","-tag:v","hvc1",encoded.toString()),"encode");
        Path probe=temp.resolve("probe.json");
        Process p=new ProcessBuilder("/opt/homebrew/bin/ffprobe","-v","error","-select_streams","v:0","-show_entries", "stream=pix_fmt,color_range,color_space,color_transfer,color_primaries","-of","json",encoded.toString()).redirectOutput(probe.toFile()).start();
        assertTrue(p.waitFor(10,TimeUnit.SECONDS));assertEquals(0,p.exitValue());
        Map<?,?> stream=(Map<?,?>)((List<?>)Json.parseObject(Files.readString(probe)).get("streams")).getFirst();
        assertEquals("yuv420p",stream.get("pix_fmt"));assertEquals("tv",stream.get("color_range"));
        for(String key:List.of("color_space","color_transfer","color_primaries"))assertEquals("bt709",stream.get(key));
        run(List.of(ffmpeg,"-v","error","-y","-i",encoded.toString(),"-frames:v","1","-pix_fmt","rgb24","-f","rawvideo",actual.toString()),"decode");
        byte[] source=Files.readAllBytes(expected),decoded=Files.readAllBytes(actual);
        assertEquals(source.length,decoded.length);
        // Interior bar pixels avoid unavoidable 4:2:0 edge subsampling.
        double error=0;int samples=0;
        for(int y:new int[]{8,16,24})for(int x:new int[]{8,26,44,62,80,98,118})for(int c=0;c<3;c++) {
            int i=(y*128+x)*3+c;error+=Math.abs((source[i]&255)-(decoded[i]&255));samples++;
        }
        assertTrue(error/samples<4,"RGB round-trip mean error: "+error/samples);
        assertThrows(IllegalArgumentException.class,()->Main.finishExportFilter("[0:v]null"));
    }
}
