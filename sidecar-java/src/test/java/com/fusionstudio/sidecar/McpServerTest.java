package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.ai.Json;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class McpServerTest {
    private final HttpClient client=HttpClient.newHttpClient();
    private HttpResponse<String> post(String url, String header, String token, Object body) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create(url)).header("Content-Type","application/json");
        if(header!=null) builder.header(header,token);
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static Map<String,Object> call(String name,Map<String,Object> args) {
        return Map.of("jsonrpc","2.0","id",1,"method","tools/call","params",Map.of("name",name,"arguments",args));
    }
    @Test void boundedControlsCannotAcceptPathsOrNonfiniteValues() {
        assertDoesNotThrow(()->McpServer.validatePatch(Map.of("backYawDeg",-0.8,"frontGain",1.1)));
        for (Map<String,Object> patch:List.of(Map.<String,Object>of("path","/etc/passwd"),Map.<String,Object>of("backYawDeg",90),Map.<String,Object>of("frontGain",Double.NaN),Map.<String,Object>of())) {
            assertThrows(IllegalArgumentException.class,()->McpServer.validatePatch(patch));
        }
        assertFalse(ApiSecurity.matches(ApiSecurity.UI_TOKEN,"invalid"));
    }
    @Test void authenticatedScopedProtocolAndRevocation() throws Exception {
        McpServer mcp=new McpServer();
        HttpServer app=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        app.createContext("/mcp-control",mcp::control); app.start();
        String control="http://127.0.0.1:"+app.getAddress().getPort()+"/mcp-control";
        Map<String,Object> state=Map.of("clip","clip-1","calibration",Map.of("frontGain",1),"busy",false,"path","/secret");
        try {
            assertEquals(403,post(control,null,null,Map.of("action","enable","state",state)).statusCode());
            var enabled=post(control,"X-Fusion-UI-Token",ApiSecurity.UI_TOKEN,Map.of("action","enable","state",state));
            assertEquals(200,enabled.statusCode());
            Map<String,Object> info=Json.parseObject(enabled.body());
            String url=(String)info.get("url"), token=(String)info.get("token");
            assertEquals(403,post(url,"Authorization","Bearer "+ApiSecurity.UI_TOKEN,call("get_state",Map.of())).statusCode());
            assertEquals(403,post(control,"X-Fusion-UI-Token",token,Map.of("action","disable")).statusCode());
            var init=post(url,"Authorization","Bearer "+token,Map.of("jsonrpc","2.0","id",1,"method","initialize","params",Map.of("protocolVersion","2025-03-26")));
            assertTrue(init.body().contains("protocolVersion"));
            var read=post(url,"Authorization","Bearer "+token,call("get_state",Map.of()));
            assertFalse(read.body().contains("/secret"));
            assertFalse(read.body().contains(ApiSecurity.UI_TOKEN));
            var bad=post(url,"Authorization","Bearer "+token,call("open_file",Map.of("path","/etc/passwd")));
            assertTrue(bad.body().contains("error"));
            assertTrue(post(url,"Authorization","Bearer "+token,call("set_calibration",Map.of("backYawDeg",100))).body().contains("error"));
            assertTrue(post(url,"Authorization","Bearer "+token,call("set_calibration",Map.of("backYawDeg",-1))).body().contains("queued"));
            var polled=post(control,"X-Fusion-UI-Token",ApiSecurity.UI_TOKEN,Map.of("action","poll","session",token,"state",state));
            assertTrue(polled.body().contains("backYawDeg"));
            var rotated=post(control,"X-Fusion-UI-Token",ApiSecurity.UI_TOKEN,Map.of("action","enable","state",state));
            Map<String,Object> next=Json.parseObject(rotated.body());
            assertNotEquals(token,next.get("token"));
            assertEquals(403,post((String)next.get("url"),"Authorization","Bearer "+token,call("get_state",Map.of())).statusCode());
            var rejectedOrigin=HttpRequest.newBuilder(URI.create((String)next.get("url")))
                .header("Authorization","Bearer "+next.get("token")).header("Origin","https://evil.example")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(call("get_state",Map.of())))).build();
            assertEquals(403,client.send(rejectedOrigin,HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(200,post(control,"X-Fusion-UI-Token",ApiSecurity.UI_TOKEN,Map.of("action","disable")).statusCode());
            assertEquals(409,post(control,"X-Fusion-UI-Token",ApiSecurity.UI_TOKEN,Map.of("action","poll","session",next.get("token"),"state",state)).statusCode());
        } finally { mcp.stop();app.stop(0); }
    }
    private static Map<String,Object> previewFixture() {
        String jpeg=Base64.getEncoder().encodeToString(new byte[]{(byte)255,(byte)216,(byte)255,0,(byte)255,(byte)217});
        return Map.of("images",List.of(
            Map.of("view","front","width",640,"height",621,"sourceTimeSec",1.0,"data",jpeg),
            Map.of("view","back","width",640,"height",621,"sourceTimeSec",1.1,"data",jpeg),
            Map.of("view","stitched","width",1280,"height",640,"sourceTimeSec",1.0,"data",jpeg)));
    }
    @Test void previewBridgeValidatesShapeEncodingAndBounds() {
        assertEquals(7,McpPreview.content(previewFixture(),Map.of()).size());
        assertThrows(IllegalArgumentException.class,()->McpPreview.content(Map.of("images",List.of()),Map.of()));
        List<Object> images=new ArrayList<>((List<?>)previewFixture().get("images"));
        for (Map<String,Object> invalid:List.of(
            Map.<String,Object>of("view","front","width",5000,"height",621,"sourceTimeSec",1,"data","/9j/AP/Z"),
            Map.<String,Object>of("view","front","width",640,"height",621,"sourceTimeSec",Double.NaN,"data","/9j/AP/Z"),
            Map.<String,Object>of("view","front","width",640,"height",621,"sourceTimeSec",1,"data","file:///etc/passwd"),
            Map.<String,Object>of("view","front","width",640,"height",621,"sourceTimeSec",1,"data","A".repeat(McpPreview.MAX_IMAGE_BASE64+1)))) {
            images.set(0,invalid);
            assertThrows(IllegalArgumentException.class,()->McpPreview.content(Map.of("images",images),Map.of()));
        }
    }
    @Test void capturesReturnMcpImagesThroughOnlyTheAuthenticatedUiBridge() throws Exception {
        McpServer mcp=new McpServer();
        HttpServer app=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        app.createContext("/mcp-control",mcp::control);app.start();
        String control="http://127.0.0.1:"+app.getAddress().getPort()+"/mcp-control";
        Map<String,Object> state=Map.of("clip","clip-1","calibration",Map.of("frontGain",1),"busy",false);
        try {
            Map<String,Object> enabled=Json.parseObject(post(control,"X-Fusion-UI-Token",ApiSecurity.UI_TOKEN,Map.of("action","enable","state",state)).body());
            String url=(String)enabled.get("url"), token=(String)enabled.get("token");
            assertTrue(post(url,"Authorization","Bearer "+token,call("capture_previews",Map.of("path","/secret"))).body().contains("error"));
            var capture=java.util.concurrent.CompletableFuture.supplyAsync(()-> {
                try { return post(url,"Authorization","Bearer "+token,call("capture_previews",Map.of())); }
                catch(Exception e) { throw new RuntimeException(e); }
            });
            Map<String,Object> command=null;
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while(command==null && System.nanoTime()<deadline) {
                Map<String,Object> polled=Json.parseObject(post(control,"X-Fusion-UI-Token",ApiSecurity.UI_TOKEN,Map.of("action","poll","session",token,"state",state)).body());
                if(polled.get("command") instanceof Map<?,?> c) command=Json.parseObject(Json.write(c));
                else java.util.concurrent.locks.LockSupport.parkNanos(10_000_000);
            }
            assertNotNull(command);
            assertEquals("capture_previews",command.get("type"));
            Map<String,Object> imageReply=new LinkedHashMap<>(previewFixture());
            imageReply.put("id",command.get("id"));imageReply.put("state",state);
            // An MCP bearer token cannot supply screenshots through the UI API.
            assertEquals(403,post(control,"X-Fusion-UI-Token",token,Map.of("action","poll","session",token,"state",state,"capture",imageReply)).statusCode());
            assertEquals(200,post(control,"X-Fusion-UI-Token",ApiSecurity.UI_TOKEN,Map.of("action","poll","session",token,"state",state,"capture",imageReply)).statusCode());
            var response=capture.get(2,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(200,response.statusCode());
            Map<String,Object> result=Json.parseObject(Json.write(Json.parseObject(response.body()).get("result")));
            List<?> content=(List<?>)result.get("content");
            assertEquals(3,content.stream().filter(block->block instanceof Map<?,?> b && "image".equals(b.get("type"))).count());
            assertFalse(response.body().contains(ApiSecurity.UI_TOKEN));
            assertFalse(post(url,"Authorization","Bearer "+token,call("get_state",Map.of())).body().contains("image/jpeg"));
        } finally { mcp.stop();app.stop(0); }
    }

}
