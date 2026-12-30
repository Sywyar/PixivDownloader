package top.sywyar.pixivdownload.plugin;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.SpringTestRuntime;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static top.sywyar.pixivdownload.plugin.PluginTestArtifacts.zipDirectoryAsJar;

/** 真实装载契约包、可选 AI 插件与现场编译的使用方；模型服务由本机 HTTP 夹具代替。 */
final class MultimodalInferenceFixture implements AutoCloseable {

    final AtomicReference<String> requestUrl = new AtomicReference<>();
    final AtomicReference<String> requestText = new AtomicReference<>();
    final AtomicReference<String> reply = new AtomicReference<>("a picture");
    final AtomicInteger requests = new AtomicInteger();
    final AtomicReference<String> authorization = new AtomicReference<>();
    final AtomicReference<ChatTarget> chatTarget = new AtomicReference<>();
    final AtomicReference<Runnable> beforeChatReply = new AtomicReference<>();
    final AtomicReference<String> rawReply = new AtomicReference<>();
    final AtomicInteger status = new AtomicInteger(200);
    private final Path root;
    private HttpServer server;

    MultimodalInferenceFixture(Path root) {
        this.root = root;
    }

    static boolean classesAvailable(boolean withAi) {
        return SpringTestRuntime.classesAvailable("multimodal-inference-contract.plugin.classes")
                && SpringTestRuntime.classesAvailable("multimodal-inference-api.classes")
                && (!withAi || SpringTestRuntime.classesAvailable("ai.plugin.classes"));
    }

    void prepare(boolean withAi) throws IOException {
        Path plugins = Files.createDirectories(root.resolve("plugins"));
        install(plugins, "multimodal-inference-contract",
                Path.of(System.getProperty("multimodal-inference-contract.plugin.classes")));
        if (withAi) {
            install(plugins, "ai", Path.of(System.getProperty("ai.plugin.classes")));
            startServer();
        }
        install(plugins, "image-reader", compileConsumer());
    }

    private static void install(Path plugins, String id, Path classes) throws IOException {
        Path artifact = plugins.resolve(id + ".jar");
        String packaged = System.getProperty("multimodal.fixture." + id + ".jar");
        if (packaged == null) {
            zipDirectoryAsJar(classes, artifact);
        } else {
            Files.copy(Path.of(packaged), artifact);
        }
        PluginTestProvenance.writeVerifiedLocalUpload(plugins, artifact);
    }

    private void startServer() throws IOException {
        server = startUpstream();
        Path config = root.resolve("config/plugins/ai.properties");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "ai.enabled=true\nai.base-url=" + baseUrl() + "\nai.model=fixture-model\n",
                StandardCharsets.UTF_8);
    }

    HttpServer startUpstream() throws IOException {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/models", exchange -> {
            String supplied = exchange.getRequestHeaders().getFirst("Authorization");
            authorization.set(supplied);
            if (supplied == null) {
                writeResponse(exchange, 401, "{}".getBytes(StandardCharsets.UTF_8));
            } else {
                writeResponse(exchange, 200, "{\"data\":[{\"id\":\"fixture-model\"}]}".getBytes(StandardCharsets.UTF_8));
            }
        });
        upstream.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            String authorizationHeader = exchange.getRequestHeaders().getFirst("Authorization");
            authorization.set(authorizationHeader);
            var mapper = JsonMapper.builderWithJackson2Defaults().build();
            var body = mapper.readTree(exchange.getRequestBody());
            chatTarget.set(new ChatTarget(exchange.getLocalAddress().getPort(), body.path("model").asString(),
                    authorizationHeader));
            var parts = body.path("messages").path(0).path("content");
            requestText.set(parts.path(0).path("text").asString());
            requestUrl.set(parts.path(1).path("image_url").path("url").asString());
            String raw = rawReply.get();
            byte[] response = raw != null ? raw.getBytes(StandardCharsets.UTF_8)
                    : mapper.writeValueAsBytes(Map.of("choices", List.of(Map.of(
                            "message", Map.of("role", "assistant", "content", reply.get()), "finish_reason", "stop"))));
            Runnable beforeReply = beforeChatReply.getAndSet(null);
            if (beforeReply != null) beforeReply.run();
            writeResponse(exchange, status.get(), response);
        });
        upstream.start();
        return upstream;
    }

    record ChatTarget(int port, String model, String authorization) {}

    private static void writeResponse(com.sun.net.httpserver.HttpExchange exchange, int status, byte[] response)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, response.length);
        try (var output = exchange.getResponseBody()) {
            output.write(response);
        }
    }

    String baseUrl() {
        return baseUrl(server);
    }

    static String baseUrl(HttpServer upstream) {
        return "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
    }

    private Path compileConsumer() throws IOException {
        Path source = Files.createDirectories(root.resolve("consumer-source")).resolve("ImageReaderPlugin.java");
        try (var input = getClass().getResourceAsStream("/multimodal-inference/ImageReaderPlugin.java")) {
            Files.copy(java.util.Objects.requireNonNull(input), source);
        }
        Path classes = Files.createDirectories(root.resolve("consumer-classes"));
        var diagnostics = new ByteArrayOutputStream();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var arguments = new ArrayList<>(List.of("-encoding", "UTF-8", "-parameters", "-proc:none",
                "--release", Integer.toString(Runtime.version().feature()),
                "-classpath", classpath + java.io.File.pathSeparator
                        + System.getProperty("multimodal-inference-api.classes"),
                "-d", classes.toString(), source.toString()));
        if (ToolProvider.getSystemJavaCompiler().run(null, diagnostics, diagnostics,
                arguments.toArray(String[]::new)) != 0) {
            throw new IOException(diagnostics.toString(StandardCharsets.UTF_8));
        }
        Files.writeString(classes.resolve("plugin.properties"), """
                plugin.id=image-reader
                plugin.version=0.0.1
                plugin.requires=2.0
                plugin.dependencies=multimodal-inference-contract@>=1.0.0
                plugin.class=example.imagereader.ImageReaderPlugin
                plugin.provider=fixture
                plugin.description=Image reader fixture
                pixiv.display-namespace=image-reader
                pixiv.display-name-key=plugin.name
                pixiv.description-key=plugin.summary
                pixiv.icon-key=sparkles
                pixiv.color-token=teal
                pixiv.kind=feature
                pixiv.configuration-classes=example.imagereader.ImageReaderPlugin$Beans
                pixiv.lifecycle-policy=process-restart
                pixiv.execution-mode=host-process-full-trust
                """, StandardCharsets.UTF_8);
        return classes;
    }

    @Override
    public void close() {
        if (server != null) {
            server.stop(0);
        }
    }
}
