package com.fusionstudio.sidecar;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StabilizationExportTest {
    @TempDir Path temp;
    private byte[] frame(String filter,String suffix) throws Exception {
        Path log=temp.resolve(suffix+".log"),out=temp.resolve(suffix+".rgb");
        Process p=new ProcessBuilder("/opt/homebrew/bin/ffmpeg","-v","error","-y","-f","lavfi","-i","testsrc2=size=128x64:rate=1:duration=1", "-vf",filter,"-frames:v","1","-pix_fmt","rgb24","-f","rawvideo",out.toString()).redirectError(log.toFile()).start();
        assertTrue(p.waitFor(15,TimeUnit.SECONDS));
        assertEquals(0,p.exitValue(),()-> {try{return Files.readString(log);}catch(Exception e){return e.toString();}});
        return Files.readAllBytes(out);
    }
    @Test void namedStabilizationCommandsApplyBeforeTheFirstFrame() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/opt/homebrew/bin/ffmpeg")));
        Path script=temp.resolve("stabilization.txt");
        Files.writeString(script,"0.000 v360@stab yaw 15, v360@stab pitch -20, v360@stab roll 7;\n");
        String tail=Main.stabilizationTail(script);
        String commandFilter=tail.substring(1,tail.length()-3);
        byte[] commanded=frame(commandFilter,"commanded");
        byte[] expected=frame("format=gbrp,v360=equirect:equirect:interp=lanczos:reset_rot=1:rorder=ypr:yaw=15:pitch=-20:roll=7","static");
        assertEquals(128*64*3,commanded.length);
        assertArrayEquals(expected,commanded,"sendcmd must rotate frame zero exactly like static v360 options");
    }
}
