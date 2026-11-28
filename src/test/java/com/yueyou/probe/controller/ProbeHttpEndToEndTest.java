package com.yueyou.probe.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

/**
 * 真实 HTTP 端到端测试：启动完整 Spring 容器 + 内嵌 Tomcat（随机端口），
 * 用 JDK {@link HttpClient} 发起真实 TCP 请求，验证报文与状态码。
 *
 * <p>与 {@link ProbeControllerContractTest} 的分工：那边用 standalone MockMvc 验证 Controller 自身逻辑（快、不启容器），
 * 这边验证"经过 Tomcat、Jackson 反序列化、异常处理"之后的真实线上行为。
 *
 * <p>目标全部用本机端口构造，不依赖公网，结果确定。
 */
@Tag("e2e")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProbeHttpEndToEndTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Autowired
    private Environment environment;

    @Test
    void probesRealListeningPortOverHttp() throws Exception {
        try (ServerSocket listening = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
            HttpResponse<String> response = probe("127.0.0.1", listening.getLocalPort());

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("content-type").orElse("")).contains("application/json");
            assertThat(response.body())
                    .contains("\"status\":\"CONNECTED\"")
                    .contains("\"latencyMs\":")
                    .contains("\"resolvedIp\":\"127.0.0.1\"");

        }
    }

    @Test
    void reportsRefusedForClosedPortOverHttp() throws Exception {
        HttpResponse<String> response = probe("127.0.0.1", findFreePort());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"REFUSED\"");
    }

    @Test
    void rejectsIllegalPortOverHttp() throws Exception {
        HttpResponse<String> response = postBody("{\"host\":\"127.0.0.1\",\"port\":70000}");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("\"status\":400").contains("port must be in range 1..65535");
    }

    @Test
    void rejectsNonNumericPortOverHttp() throws Exception {
        HttpResponse<String> response = postBody("{\"host\":\"127.0.0.1\",\"port\":\"abc\"}");

        assertThat(response.statusCode()).isEqualTo(400);
    }

    @Test
    void rejectsMissingHostOverHttp() throws Exception {
        HttpResponse<String> response = postBody("{\"port\":443}");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("host");
    }

    @Test
    void rejectsMissingPortOverHttp() throws Exception {
        HttpResponse<String> response = postBody("{\"host\":\"127.0.0.1\"}");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("port is required");
    }

    @Test
    void rejectsIllegalHostCharactersOverHttp() throws Exception {
        HttpResponse<String> response = postBody("{\"host\":\"baidu.com; rm -rf /\",\"port\":443}");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("unsupported characters");
    }

    @Test
    void rejectsGetOnPostEndpoint() throws Exception {
        // 接口统一为 POST 后，GET 应当被拒绝（405）
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(uri("/api/v1/probe"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build());

        assertThat(response.statusCode()).isEqualTo(405);
    }

    @Test
    void servesOpenApiDocument() throws Exception {
        HttpResponse<String> response = get("/v3/api-docs");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("\"/api/v1/probe\"")
                .contains("\"/api/v1/probes\"")
                .contains("ProbeResponse");
    }

    @Test
    void documentsFieldLevelExamples() throws Exception {
        HttpResponse<String> response = get("/v3/api-docs");

        assertThat(response.statusCode()).isEqualTo(200);
        // 数组字段的 example 必须是 JSON 数组，而不是被转义成字符串——
        // 写成字符串时 Knife4j/Postman 只会看到一个 "[...]" 文本，没法直接调试
        assertThat(response.body())
                .as("数组示例不能退化成转义字符串")
                .doesNotContain("\"example\":\"[")
                .contains("\"example\":[{\"host\":\"www.baidu.com\",\"port\":443}")
                .contains("\"example\":[{\"host\":\"www.baidu.com\",\"port\":443,\"status\":\"CONNECTED\"");
    }

    @Test
    void servesKnife4jUi() throws Exception {
        HttpResponse<String> response = get("/doc.html");

        assertThat(response.statusCode()).isEqualTo(200);
        // Knife4j 的页面是一个 Vue 应用，静态资源都挂在 /webjars 下
        assertThat(response.body())
                .contains("webjars/js/app.")
                .contains("id=app");
    }

    @Test
    void servesOpenApiGroupsConfigForTheUi() throws Exception {
        // Knife4j 先拉 swagger-config 拿到 api-docs 地址，再去取文档；这个端点缺了界面就是空的
        HttpResponse<String> response = get("/v3/api-docs/swagger-config");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("/v3/api-docs");
    }
    private HttpResponse<String> probe(String host, int port) throws IOException, InterruptedException {
        return postBody("{\"host\":\"" + host + "\",\"port\":" + port + "}");
    }

    private HttpResponse<String> postBody(String json) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri("/api/v1/probe"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return send(request);
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder()
                .uri(uri(path))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build());
    }
    private URI uri(String path) {
        int port = Integer.parseInt(environment.getProperty("local.server.port"));
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
