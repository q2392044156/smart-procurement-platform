package com.procuremind.platform;

import com.procuremind.platform.anno.CurrentUser;
import com.procuremind.platform.controller.AgentController;
import com.procuremind.platform.exception.BusinessException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.reactive.function.client.WebClient;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class AgentProxyTest {
    private HttpServer server;
    private AgentController proxy;
    private final AtomicReference<String> forwarded = new AtomicReference<>();

    @BeforeEach void setup() throws Exception {
        var user = new CurrentUser(7L,"buyer","buyer",1L,Set.of(),Set.of("agent:use"));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user,null));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            forwarded.set(exchange.getRequestHeaders().getFirst("X-User-Id"));
            String response = path.equals("/api/history")
                ? "{\"conversations\":[{\"thread_id\":\"mine\"}]}" : "{}";
            byte[] data = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        proxy = new AgentController(WebClient.builder(),"http://127.0.0.1:"+server.getAddress().getPort(),true,"test");
    }

    @AfterEach void close() {
        server.stop(0);
        SecurityContextHolder.clearContext();
    }

    @Test void downloadsCarryIdentityAndDisableActiveContentPreview() {
        assertThrows(BusinessException.class, () -> proxy.file("unowned.html"));
        var result = proxy.file("a".repeat(32)+"_图表.html");
        assertEquals("7",forwarded.get());
        assertTrue(result.getHeaders().getContentDisposition().isAttachment());
    }

    @Test void onlyOwnThreadsCanResume() {
        assertThrows(BusinessException.class, () -> proxy.resume("other","{}"));
        assertNotNull(proxy.resume("mine","{}"));
        proxy.historyMessages("mine");
        assertEquals("7",forwarded.get());
        proxy.deleteHistory("mine");
        assertEquals("7",forwarded.get());
    }
}
