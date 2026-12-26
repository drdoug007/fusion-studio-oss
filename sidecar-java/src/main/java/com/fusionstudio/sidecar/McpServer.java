package com.fusionstudio.sidecar;

import com.fusionstudio.sidecar.ai.Json;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executors;

/** An opt-in, path-free MCP capability for the currently selected clip only. */
final class McpServer {
    private HttpServer server;
    private String token = "";
    private long heartbeat;
    private Map<String, Object> state = Map.of();
    private Map<String, Object> pending;
    private Object lastResult = Map.of();
    private String captureId;
    private List<Object> capturedContent;
    private boolean captureFailed;
    private static final Set<String> STATE_FIELDS = Set.of(
        "lensMode", "syncOffsetSec", "frontSyncSec", "backSyncSec", "lensFovDeg", "featherDeg",
        "backYawDeg", "backPitchDeg", "backRollDeg", "backGain", "frontGain",
        "backRedGain", "backGreenGain", "backBlueGain", "frontRedGain", "frontGreenGain", "frontBlueGain",
        "frontSat", "backSat", "frontCenterX", "frontCenterY", "backCenterX", "backCenterY",
        "frontRadius", "backRadius", "edgeLift");
    McpServer() {
        var watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "mcp-session-watchdog"); thread.setDaemon(true); return thread;
        });
        watchdog.scheduleWithFixedDelay(() -> {
            synchronized (this) {
                if (server != null && System.currentTimeMillis()-heartbeat > 10000) stop();
            }
        }, 2, 2, java.util.concurrent.TimeUnit.SECONDS);
    }
    private static final Map<String, double[]> LIMITS = Map.ofEntries(
        Map.entry("lensFovDeg", new double[]{150,220}), Map.entry("featherDeg", new double[]{0,30}),
        Map.entry("backYawDeg", new double[]{-15,15}), Map.entry("backPitchDeg", new double[]{-15,15}),
        Map.entry("backRollDeg", new double[]{-15,15}), Map.entry("frontSyncSec", new double[]{0,1}),
        Map.entry("backSyncSec", new double[]{0,1}), Map.entry("frontGain", new double[]{0.5,1.5}),
        Map.entry("backGain", new double[]{0.5,1.5}));

    synchronized void control(HttpExchange ex) throws IOException {
        if (ApiSecurity.preflight(ex)) return;
        if (!ex.getRequestURI().getPath().equals("/mcp-control") || !ex.getRequestMethod().equals("POST")) { reply(ex,405,Map.of("error","POST required")); return; }
        try {
            Map<String,Object> body = object(read(ex, McpPreview.MAX_CONTROL_BYTES));
            String action = String.valueOf(body.get("action"));
            if (action.equals("enable")) {
                stop();
                state = safeState(body.get("state")); heartbeat = System.currentTimeMillis();
                token = ApiSecurity.token();
                server = HttpServer.create(new InetSocketAddress("127.0.0.1",0), 0);
                server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
                server.createContext("/mcp", this::rpc); server.start();
                reply(ex,200,Map.of("url","http://127.0.0.1:"+server.getAddress().getPort()+"/mcp", "token",token));
            } else if (action.equals("disable")) {
                if (!body.containsKey("session") || ApiSecurity.matches(token,(String)body.get("session"))) stop();
                reply(ex,200,Map.of("enabled",false));
            }
            else if (action.equals("poll") && server != null && ApiSecurity.matches(token,(String)body.get("session"))) {
                state = safeState(body.get("state")); heartbeat = System.currentTimeMillis();
                if (body.containsKey("result")) lastResult = body.get("result");
                if (captureId != null && body.get("capture") instanceof Map<?,?> capture && captureId.equals(capture.get("id"))) {
                    try {
                        capturedContent = McpPreview.content(capture, safeState(capture.get("state")));
                    } catch (IllegalArgumentException e) { captureFailed = true; }
                    notifyAll();
                }
                Map<String,Object> response = new LinkedHashMap<>();
                response.put("command",pending); pending=null;
                reply(ex,200,response);
            } else reply(ex,409,Map.of("error","MCP session is disabled or expired"));
        } catch (IllegalArgumentException | ClassCastException e) { reply(ex,400,Map.of("error","Invalid control request")); }
    }
    private static Map<String,Object> safeState(Object value) {
        Map<String,Object> input = object(value);
        Map<String,Object> result = new LinkedHashMap<>();
        // Never publish filesystem paths, credentials, or arbitrary UI state.
        String clip = String.valueOf(input.getOrDefault("clip","Selected clip"));
        result.put("clip",clip.substring(0,Math.min(clip.length(),100)));
        result.put("busy", Boolean.TRUE.equals(input.get("busy")));
        Map<String,Object> calibration = object(input.get("calibration"));
        Map<String,Object> filtered = new LinkedHashMap<>();
        for (String key : STATE_FIELDS) if (calibration.get(key) instanceof Number n && Double.isFinite(n.doubleValue()) && Math.abs(n.doubleValue())<=1e6) filtered.put(key,n);
        result.put("calibration",filtered);
        Map<?,?> supplied=input.get("lensModel") instanceof Map<?,?> model ? model : Map.of();
        Object max=supplied.get("maxFovDeg");
        Double maxFov=max instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue()>=180 && n.doubleValue()<=220 ? n.doubleValue() : null;
        boolean available=Boolean.TRUE.equals(supplied.get("metadataAvailable")) && maxFov!=null;
        boolean usable=available && Boolean.TRUE.equals(supplied.get("metadataUsable"))
                && filtered.get("lensFovDeg") instanceof Number n && n.doubleValue()<=maxFov;
        boolean absoluteUsable=usable && Boolean.TRUE.equals(supplied.get("absoluteMetadataUsable"));
        double selectedMode=filtered.get("lensMode") instanceof Number n ? n.doubleValue() : 0;
        String selected=selectedMode==2 ? "metadata_absolute" : selectedMode==1 ? "metadata_radial" : "nominal";
        Map<String,Object> lensModel=new LinkedHashMap<>();
        lensModel.put("selected",selected);lensModel.put("effective",selectedMode==2 ? (absoluteUsable ? selected : "nominal") : (selectedMode==1 && usable ? selected : "nominal"));
        lensModel.put("metadataAvailable",available);lensModel.put("metadataUsable",usable);
        lensModel.put("absoluteMetadataUsable",absoluteUsable);
        lensModel.put("maxFovDeg",maxFov);lensModel.put("experimental",true);
        result.put("lensModel",lensModel);
        Map<?,?> suppliedPreview=input.get("preview") instanceof Map<?,?> p ? p : Map.of();
        double duration=boundedPreviewNumber(suppliedPreview.get("durationSec"));
        double time=boundedPreviewNumber(suppliedPreview.get("timeSec"));
        boolean previewReady=Boolean.TRUE.equals(suppliedPreview.get("ready")) && duration>0 && time<=duration
                && suppliedPreview.get("timeSec") instanceof Number suppliedTime && suppliedTime.doubleValue()==time;
        boolean adaptiveAvailable=selectedMode==2 && absoluteUsable && Boolean.TRUE.equals(suppliedPreview.get("adaptiveAvailable"));
        result.put("preview",Map.of("durationSec",duration,"timeSec",time,"ready",previewReady,
                "seeking",Boolean.TRUE.equals(suppliedPreview.get("seeking")),"playing",Boolean.TRUE.equals(suppliedPreview.get("playing")),
                "adaptiveSeams",Boolean.TRUE.equals(suppliedPreview.get("adaptiveSeams")),
                "adaptiveActive",adaptiveAvailable && Boolean.TRUE.equals(suppliedPreview.get("adaptiveSeams")) && Boolean.TRUE.equals(suppliedPreview.get("adaptiveActive")),
                "adaptiveAvailable",adaptiveAvailable));
        return result;
    }
    private static double boundedPreviewNumber(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue()) && n.doubleValue()>=0 && n.doubleValue()<=86400 ? n.doubleValue() : 0;
    }
    synchronized void stop() {
        if (server != null) server.stop(0);
        server=null; token=""; pending=null; state=Map.of(); lastResult=Map.of();
        captureId=null; capturedContent=null; captureFailed=false; notifyAll();
    }
    private synchronized void rpc(HttpExchange ex) throws IOException {
        if (!ApiSecurity.loopbackHost(ex) || ex.getRequestHeaders().containsKey("Origin") || !ApiSecurity.matches("Bearer "+token, ex.getRequestHeaders().getFirst("Authorization")) || server == null) {
            reply(ex,403,Map.of("error","Forbidden")); return;
        }
        if (!ex.getRequestURI().toString().equals("/mcp")) { reply(ex,404,Map.of()); return; }
        if (!ex.getRequestMethod().equals("POST")) { reply(ex,405,Map.of()); return; }
        Object id=null;
        try {
            Map<String,Object> request=object(read(ex, 65536)); id=request.get("id");
            if (!"2.0".equals(request.get("jsonrpc"))) throw new IllegalArgumentException();
            if (id == null) { ex.sendResponseHeaders(202,-1); ex.close(); return; }
            if (!(id instanceof String || id instanceof Number)) throw new IllegalArgumentException();
            String method=String.valueOf(request.get("method"));
            Object result;
            switch(method) {
                case "initialize" -> {
                    Map<String,Object> params=object(request.get("params"));
                    String requested=String.valueOf(params.get("protocolVersion"));
                    String version=Set.of("2024-11-05","2025-03-26","2025-06-18").contains(requested)?requested:"2025-03-26";
                    result=Map.of("protocolVersion",version,"capabilities",Map.of("tools",Map.of()),"serverInfo",Map.of("name","FusionStudio Scoped Controls","version","1.1"));
                }
                case "ping" -> result=Map.of();
                case "tools/list" -> result=Map.of("tools",tools());
                case "tools/call" -> {
                    if (System.currentTimeMillis()-heartbeat>5000) throw new IllegalArgumentException("App disconnected; re-enable MCP in the app");
                    Map<String,Object> params=object(request.get("params"));
                    Map<String,Object> args=params.get("arguments")==null?Map.of():object(params.get("arguments"));
                    String name=String.valueOf(params.get("name"));
                    if (name.equals("capture_previews") && args.isEmpty()) {
                        reply(ex,200,Map.of("jsonrpc","2.0","id",id,"result",capturePreviews()));
                        return;
                    }
                    Object payload;
                    if (name.equals("get_state") && args.isEmpty()) payload=Map.of("state",state,"lastCommandResult",lastResult);
                    else if (name.equals("set_preview")) {
                        validatePreviewPatch(args,object(state.get("preview")));
                        if (Boolean.TRUE.equals(state.get("busy")) || pending!=null || captureId!=null) throw new IllegalArgumentException("App busy");
                        String commandId=UUID.randomUUID().toString();
                        pending=Map.of("id",commandId,"type","set_preview","patch",args,"createdAt",System.currentTimeMillis());
                        payload=Map.of("queued",true,"commandId",commandId,"note","Preview only; no calibration saved. Confirm lastCommandResult and preview.seeking=false before capture. Seeking pauses; play separately.");
                    }
                    else if (name.equals("set_calibration")) {
                        validatePatch(args);
                        if (args.containsKey("lensFovDeg") && !object(state.get("lensModel")).get("selected").equals("nominal")) {
                            Map<String,Object> lensModel=object(state.get("lensModel"));
                            if (!Boolean.TRUE.equals(lensModel.get("metadataAvailable")) || ((Number)args.get("lensFovDeg")).doubleValue()>((Number)lensModel.get("maxFovDeg")).doubleValue()) {
                                reply(ex,200,Map.of("jsonrpc","2.0","id",id,"result",toolError("FOV exceeds the selected metadata lens model domain. Switch to nominal mode or use a supported FOV."))); return;
                            }
                        }
                        payload=queueCalibration(args);
                    } else if (name.equals("set_lens_mode")) {
                        if (args.size()!=1 || !(args.get("mode") instanceof String mode) || !Set.of("nominal","metadata_radial","metadata_absolute").contains(mode)) throw new IllegalArgumentException();
                        if (!mode.equals("nominal") && !Boolean.TRUE.equals(object(state.get("lensModel")).get(mode.equals("metadata_absolute") ? "absoluteMetadataUsable" : "metadataUsable"))) {
                            reply(ex,200,Map.of("jsonrpc","2.0","id",id,"result",toolError("Metadata radial mode is unavailable for this clip or FOV. Read get_state for availability and maxFovDeg."))); return;
                        }
                        payload=queueCalibration(Map.of("lensMode",mode.equals("metadata_absolute")?2:mode.equals("metadata_radial")?1:0));
                    } else throw new IllegalArgumentException("Unknown tool or arguments");
                    result=Map.of("content",List.of(Map.of("type","text","text",Json.write(payload))));
                }
                default -> { reply(ex,200,error(id,-32601,"Method not found")); return; }
            }
            reply(ex,200,Map.of("jsonrpc","2.0","id",id,"result",result));
        } catch (IllegalArgumentException e) { reply(ex,200,error(id,-32602,"Invalid request or controls unavailable")); }
    }
    private Object queueCalibration(Map<String,Object> patch) {
        if (Boolean.TRUE.equals(state.get("busy")) || pending!=null || captureId!=null) throw new IllegalArgumentException("App busy");
        String id=UUID.randomUUID().toString();
        pending=Map.of("id",id,"type","set_calibration","patch",patch,"createdAt",System.currentTimeMillis());
        return Map.of("queued",true,"commandId",id,"note","Read get_state for application result; calibration auto-saves for this clip.");
    }
    private static Map<String,Object> toolError(String message) {
        return Map.of("isError",true,"content",List.of(Map.of("type","text","text",message)));
    }
    /** wait() releases the monitor so UI heartbeats and capture replies can arrive. */
    private Map<String,Object> capturePreviews() {
        if (Boolean.TRUE.equals(state.get("busy")) || pending != null || captureId != null) throw new IllegalArgumentException();
        String sessionToken=token;
        String id=UUID.randomUUID().toString();
        captureId=id; capturedContent=null; captureFailed=false;
        pending=Map.of("id",id,"type","capture_previews","createdAt",System.currentTimeMillis());
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
        try {
            while (id.equals(captureId) && sessionToken.equals(token) && capturedContent==null && !captureFailed) {
                long remaining=deadline-System.nanoTime();
                if (remaining<=0) break;
                try { java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this,remaining); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            if (!id.equals(captureId) || !sessionToken.equals(token) || capturedContent==null) {
                return Map.of("isError",true,"content",List.of(Map.of("type","text","text","Preview capture unavailable, timed out, or access revoked. Keep the selected clip visible, wait for seeking to finish, and retry.")));
            }
            return Map.of("content",capturedContent);
        } finally {
            if (id.equals(captureId)) {
                captureId=null; capturedContent=null; captureFailed=false;
                if (pending!=null && id.equals(pending.get("id"))) pending=null;
            }
        }
    }
    static void validatePatch(Map<String,Object> patch) {
        if (patch.isEmpty() || patch.size()>LIMITS.size()) throw new IllegalArgumentException();
        patch.forEach((key,value)-> {
            double[] bounds=LIMITS.get(key);
            if (bounds==null || !(value instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()<bounds[0] || n.doubleValue()>bounds[1]) throw new IllegalArgumentException();
        });
    }
    static void validatePreviewPatch(Map<String,Object> patch,Map<String,Object> preview) {
        if (patch.isEmpty() || patch.size()>3 || !Boolean.TRUE.equals(preview.get("ready"))) throw new IllegalArgumentException();
        patch.forEach((key,value)-> {
            if (key.equals("timeSec")) {
                if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()<0
                        || !(preview.get("durationSec") instanceof Number duration) || n.doubleValue()>=duration.doubleValue()) throw new IllegalArgumentException();
            } else if (!(key.equals("playing") || key.equals("adaptiveSeams")) || !(value instanceof Boolean)) throw new IllegalArgumentException();
        });
        if ((patch.containsKey("timeSec") || Boolean.TRUE.equals(preview.get("seeking"))) && Boolean.TRUE.equals(patch.get("playing"))) throw new IllegalArgumentException();
        if (Boolean.TRUE.equals(patch.get("adaptiveSeams")) && !Boolean.TRUE.equals(preview.get("adaptiveAvailable"))) throw new IllegalArgumentException();
    }
    private static List<Object> tools() {
        Map<String,Object> properties=new TreeMap<>();
        LIMITS.forEach((key,b)-> properties.put(key,Map.of("type","number","minimum",b[0],"maximum",b[1])));
        return List.of(
            Map.of("name","get_state","description","Read selected clip calibration and last command result. No filesystem access.","inputSchema",Map.of("type","object","properties",Map.of(),"additionalProperties",false)),
            Map.of("name","capture_previews","description","Capture current Front, Back, and full equirectangular stitched previews as three JPEG image blocks, with source times and calibration. No file paths. Can take up to 4 seconds; keep the app visible and wait for seeking to finish. Does not change playback or calibration.","inputSchema",Map.of("type","object","properties",Map.of(),"additionalProperties",false)),
            Map.of("name","set_preview","description","Control the selected clip preview only: timeSec seeks within duration and pauses both sources; playing starts/pauses; adaptiveSeams toggles experimental preview seams. Seek and play separately. Confirm lastCommandResult and preview.seeking=false via get_state before capturing. No calibration saving, file opening or exports.","inputSchema",Map.of("type","object","properties",Map.of("timeSec",Map.of("type","number","minimum",0,"maximum",86400),"playing",Map.of("type","boolean"),"adaptiveSeams",Map.of("type","boolean")),"minProperties",1,"additionalProperties",false)),
            Map.of("name","set_lens_mode","description","Select nominal, metadata_radial or metadata_absolute (experimental) projection. Absolute uses fixed capture scale, centers and factory Back rotation; FOV is cutoff only. Read get_state for metadataUsable/absoluteMetadataUsable and maxFovDeg. Auto-saves. Queued; confirm lastCommandResult before capturing previews. No files are opened.","inputSchema",Map.of("type","object","properties",Map.of("mode",Map.of("type","string","enum",List.of("nominal","metadata_radial","metadata_absolute"))),"required",List.of("mode"),"additionalProperties",false)),
            Map.of("name","set_calibration","description","Update selected clip calibration. Auto-saves. Queued; confirm using get_state. No file or export access.","inputSchema",Map.of("type","object","properties",properties,"additionalProperties",false,"minProperties",1)));
    }
    private static Map<String,Object> error(Object id,int code,String message) {
        Map<String,Object> result=new LinkedHashMap<>(); result.put("jsonrpc","2.0");result.put("id",id);result.put("error",Map.of("code",code,"message",message));return result;
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> object(Object v) { if (!(v instanceof Map)) throw new IllegalArgumentException();return (Map<String,Object>)v; }
    private static Object read(HttpExchange ex, int limit) throws IOException {
        byte[] bytes=ex.getRequestBody().readNBytes(limit+1);
        if(bytes.length>limit) throw new IllegalArgumentException();
        String text=new String(bytes,StandardCharsets.UTF_8);
        int depth=0;boolean quoted=false,escaped=false;
        for(char c:text.toCharArray()) {
            if(quoted) {if(escaped) escaped=false; else if(c=='\\') escaped=true;else if(c=='"') quoted=false;}
            else if(c=='"') quoted=true; else if(c=='{'||c=='[') {if(++depth>16) throw new IllegalArgumentException();} else if(c=='}'||c==']') depth--;
        }
        return Json.parse(text);
    }
    private static void reply(HttpExchange ex,int status,Object body) throws IOException {
        byte[] bytes=Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type","application/json");ex.getResponseHeaders().set("Cache-Control","no-store");
        ex.sendResponseHeaders(status,bytes.length);try(var out=ex.getResponseBody()){out.write(bytes);}
    }
}
