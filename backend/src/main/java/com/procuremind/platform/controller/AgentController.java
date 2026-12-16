package com.procuremind.platform.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.procuremind.platform.pojo.ApiResponse;
import com.procuremind.platform.exception.BusinessException;
import com.procuremind.platform.anno.CurrentUser;
import com.procuremind.platform.utils.SecurityUtils;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.security.access.prepost.PreAuthorize;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

/**
 * AI 助手接入面，路由前缀 /api/v1/ai；类级 agent:use 覆盖全部端点（含 /status）。
 * 本类是反向代理：给请求补 user_id、username、request_id 与内部令牌后转发给 Agent 服务，SSE 原样透传。
 * 刻意不做：不解析对话内容、不落库、不做领域校验；会话归属只比对一次 history 索引（owns），其余交给 Agent。
 */
@RestController @RequestMapping("/api/v1/ai") @PreAuthorize("hasAuthority('agent:use')")
public class AgentController {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(AgentController.class);
    private final WebClient client;private final boolean enabled;private final String token;private final String baseUrl;
    private final HttpClient proxy=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper mapper=new ObjectMapper();
    public AgentController(WebClient.Builder builder,@Value("${procuremind.agent.base-url}")String url,@Value("${procuremind.agent.enabled}")boolean enabled,@Value("${procuremind.agent.internal-token}")String token){this.client=builder.baseUrl(url).build();this.baseUrl=url;this.enabled=enabled;this.token=token;}
    // 流式问答：agent:use；请求体原样透传并注入身份与 requestId，Agent 未启用时 503。
    @PostMapping(value="/chat/stream",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public StreamingResponseBody stream(@RequestBody String raw){check();Map<String,Object> body=identity(parse(raw));String requestId=MDC.get("requestId");return output->relay("/api/chat/stream",body,requestId,output);}
    // 人工确认或补充信息后恢复执行。平台校验会话归属，Harness 再校验本次中断标识。
    @PostMapping(value="/chat/{threadId}/resume",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public StreamingResponseBody resume(@PathVariable String threadId,@RequestBody String raw){
        check();
        if(!owns(threadId, SecurityUtils.currentUser()))
            throw new BusinessException(HttpStatus.NOT_FOUND,"会话不存在");
        Map<String,Object> body=identity(parse(raw));
        String requestId=MDC.get("requestId");
        return output->relay("/api/chat/"+threadId+"/resume",body,requestId,output);
    }
    // 会话列表：agent:use；只查当前用户 id 的历史索引，返回该用户全部会话。
    @GetMapping("/history") public ApiResponse<Object> history(){check();CurrentUser u=SecurityUtils.currentUser();Object data=client.get().uri(uri->uri.path("/api/history").queryParam("user_id",u.id()).build()).header("X-Internal-Token",token).retrieve().bodyToMono(Object.class).block(Duration.ofSeconds(10));return ApiResponse.ok(data);}
    // 会话消息 / 删除会话：agent:use；先确认 threadId 属于当前用户，否则 404，避免泄露会话存在性。
    @GetMapping("/history/{threadId}") public ApiResponse<Object> historyMessages(@PathVariable String threadId){check();CurrentUser u=SecurityUtils.currentUser();if(!owns(threadId,u))throw new BusinessException(HttpStatus.NOT_FOUND,"会话不存在");Object data=client.get().uri("/api/history/{id}/messages",threadId).header("X-User-Id",u.id().toString()).header("X-Internal-Token",token).retrieve().bodyToMono(Object.class).block(Duration.ofSeconds(10));return ApiResponse.ok(data);}
    @DeleteMapping("/history/{threadId}") public ApiResponse<Map<String,Object>> deleteHistory(@PathVariable String threadId){check();CurrentUser u=SecurityUtils.currentUser();if(!owns(threadId,u))throw new BusinessException(HttpStatus.NOT_FOUND,"会话不存在");client.delete().uri("/api/history/{id}",threadId).header("X-User-Id",u.id().toString()).header("X-Internal-Token",token).retrieve().bodyToMono(Object.class).block(Duration.ofSeconds(10));return ApiResponse.ok(Map.of("threadId",threadId,"deleted",true));}
    // 产物归属由 Harness 按当前认证用户和文件标识校验。
    @GetMapping("/files/{fileName}")
    public ResponseEntity<byte[]> file(@PathVariable String fileName) {
        check();
        if (!fileName.matches("[a-f0-9]{32}_[^/\\\\]+")) {
            throw new BusinessException(HttpStatus.NOT_FOUND, "文件不存在或已过期");
        }
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl+"/api/download/"+encoded))
                .timeout(Duration.ofSeconds(60))
                .header("X-Internal-Token", token)
                .header("X-User-Id", SecurityUtils.currentUser().id().toString()).GET().build();
        try {
            var response = proxy.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode()!=200) {
                throw new BusinessException(HttpStatus.NOT_FOUND,"文件不存在或已过期");
            }
            MediaType type = mediaType(fileName);
            // 只允许下列位图在页面内展示。SVG、HTML 等可含脚本的文件统一作为附件下载。
            boolean preview = List.of("image/png","image/jpeg","image/gif","image/webp").contains(type.toString());
            return ResponseEntity.ok().contentType(type).cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options","nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION,(preview ? "inline" : "attachment")
                            + "; filename*=UTF-8''"+encoded).body(response.body());
        } catch (java.io.IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"文件暂时无法下载");
        }
    }
    // 启用状态：agent:use；只回 enabled 开关，供前端决定是否显示助手入口。
    @GetMapping("/status") public ApiResponse<Map<String,Object>> status(){return ApiResponse.ok(Map.of("enabled",enabled));}
    private boolean owns(String threadId,CurrentUser u){Map<?,?> index=client.get().uri(uri->uri.path("/api/history").queryParam("user_id",u.id()).build()).header("X-Internal-Token",token).retrieve().bodyToMono(Map.class).block(Duration.ofSeconds(10));return index!=null&&index.get("conversations") instanceof List<?> list&&list.stream().filter(Map.class::isInstance).map(Map.class::cast).anyMatch(x->threadId.equals(String.valueOf(x.get("thread_id"))));}
    private MediaType mediaType(String name){String lower=name.toLowerCase();switch(lower.substring(lower.lastIndexOf('.')+1)){case "png":return MediaType.IMAGE_PNG;case "jpg":case "jpeg":return MediaType.IMAGE_JPEG;case "gif":return MediaType.IMAGE_GIF;case "webp":return MediaType.parseMediaType("image/webp");case "svg":return MediaType.parseMediaType("image/svg+xml");case "pdf":return MediaType.APPLICATION_PDF;case "json":return MediaType.APPLICATION_JSON;case "html":return MediaType.TEXT_HTML;case "csv":return MediaType.parseMediaType("text/csv");case "md":case "txt":return MediaType.parseMediaType("text/plain;charset=UTF-8");default:return MediaType.APPLICATION_OCTET_STREAM;}}
    // 在请求线程中用登录信息覆盖客户端传来的身份。异步转发时从请求体取用户 ID，避免依赖原线程的上下文。
    private Map<String,Object> identity(Map<String,Object> input){CurrentUser u=SecurityUtils.currentUser();Map<String,Object>b=new HashMap<>(input);b.put("user_id",u.id().toString());b.put("username",u.username());b.put("request_id",MDC.get("requestId"));return b;}
    @SuppressWarnings("unchecked")
    private Map<String,Object> parse(String raw){try{return raw==null||raw.isBlank()?new HashMap<>():mapper.readValue(raw,Map.class);}catch(Exception e){throw new BusinessException(HttpStatus.BAD_REQUEST,"请求参数格式错误");}}
    private void relay(String uri,Map<String,Object> body,String requestId,java.io.OutputStream output){
        try{
            HttpRequest request=HttpRequest.newBuilder(URI.create(baseUrl+uri))
                    .timeout(Duration.ofMinutes(10))
                    .header("Content-Type","application/json")
                    .header("Accept","text/event-stream")
                    .header("X-Internal-Token",token)
                    .header("X-User-Id",String.valueOf(body.getOrDefault("user_id","")))
                    .header("X-Request-Id",requestId==null?"":requestId)
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body),StandardCharsets.UTF_8))
                    .build();
            // 逐块转发 SSE，避免等整轮对话结束才把进度和人工确认事件交给浏览器。
            HttpResponse<InputStream> response=proxy.send(request,HttpResponse.BodyHandlers.ofInputStream());
            if(response.statusCode()/100!=2)throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"AI助手暂时不可用");
            try(InputStream in=response.body()){in.transferTo(output);output.flush();}
        }catch(BusinessException e){throw e;}
        catch(Exception e){log.error("Agent relay failed: {} {}",uri,e.toString(),e);throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"AI助手暂时不可用");}
    }
    private void check(){if(!enabled)throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"AI助手未启用，业务系统仍可正常使用");}
}
