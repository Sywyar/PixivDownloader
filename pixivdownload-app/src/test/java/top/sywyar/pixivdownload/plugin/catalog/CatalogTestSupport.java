package top.sywyar.pixivdownload.plugin.catalog;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogErrorCode;
import top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogException;
import top.sywyar.pixivdownload.plugin.catalog.repository.PluginCatalogClientProvider;
import top.sywyar.pixivdownload.plugin.catalog.repository.PluginRepository;
import top.sywyar.pixivdownload.plugin.catalog.repository.RepositoryProxyPolicy;
import top.sywyar.pixivdownload.plugin.signature.SignatureMetadata;
import top.sywyar.pixivdownload.plugin.signature.internal.envelope.EnvelopeV1Codec;
import top.sywyar.pixivdownload.plugin.signature.internal.envelope.Hashing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 受信 catalog 测试公共支撑：本地 loopback HTTP 桩（JDK 自带 {@code com.sun.net.httpserver}，不引第三方依赖、不触真实
 * 网络）+ 合成插件包字节 + sha256 计算。HTTP 桩只跑在 {@code 127.0.0.1} 上，测试用「放开非公网地址」的 HTTP 客户端对接。
 */
final class CatalogTestSupport {

    private CatalogTestSupport() {
    }

    /** 测试客户端保留仓库重定向策略，允许回环 HTTP 夹具；不验证真实代理或外站连通性。 */
    static PluginCatalogClientProvider policyFaithful() {
        // 单个夹具内复用连接，完整的不可变仓库配置变化时新建客户端。
        var clients = new ConcurrentHashMap<PluginRepository, PluginCatalogHttpClient>();
        return input -> clients.computeIfAbsent(input, repository -> {
            RepositoryProxyPolicy policy = repository.proxyPolicy();
            if (policy == RepositoryProxyPolicy.DIRECT_STRICT) {
                return new PluginCatalogHttpClient(false, true,
                        (int) repository.connectTimeoutMs(), (int) repository.readTimeoutMs());
            }
            if (policy == RepositoryProxyPolicy.PROXY_TRUSTED) {
                return new PluginCatalogHttpClient(false, true,
                        (int) repository.connectTimeoutMs(), (int) repository.readTimeoutMs(), null, Set.of("127.0.0.1"));
            }
            if (policy == RepositoryProxyPolicy.CUSTOM) {
                return new PluginCatalogHttpClient(false, true,
                        (int) repository.connectTimeoutMs(), (int) repository.readTimeoutMs(), null,
                        repository.allowRedirects(), Set.of(), true);
            }
            throw new PluginCatalogException(PluginCatalogErrorCode.PROXY_POLICY_UNSUPPORTED,
                    "unsupported proxy policy for repository " + repository.repositoryId());
        });
    }

    /** 启动一个 loopback HTTP 桩（端口随机）。 */
    static HttpServer startServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 0);
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static int port(HttpServer server) {
        return server.getAddress().getPort();
    }

    /** {@code http://127.0.0.1:<port><path>} —— 强制走 loopback 字面量（不触发 DNS）。 */
    static String loopbackUrl(HttpServer server, String path) {
        return "http://127.0.0.1:" + port(server) + path;
    }

    /** 在某路径以 200 返回固定字节。 */
    static void serveBytes(HttpServer server, String path, byte[] body) {
        server.createContext(path, exchange -> respond(exchange, 200, body));
    }

    /** 在某路径以指定状态码返回空体（无 Location）。 */
    static void serveStatus(HttpServer server, String path, int status) {
        server.createContext(path, exchange -> {
            try {
                exchange.sendResponseHeaders(status, -1);
            } finally {
                exchange.close();
            }
        });
    }

    /** 在某路径返回 302 重定向到 {@code location}（用于验证「禁用重定向」）。 */
    static void serveRedirect(HttpServer server, String path, String location) {
        server.createContext(path, exchange -> {
            try {
                exchange.getResponseHeaders().add("Location", location);
                exchange.sendResponseHeaders(302, -1);
            } finally {
                exchange.close();
            }
        });
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        try {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        } finally {
            exchange.close();
        }
    }

    /** 一份合法的解压目录形态插件包字节（根 {@code plugin.properties} + {@code classes/} 负载，可被安装器接受）。 */
    static byte[] explodedPluginZip(String id, String version, String requires) {
        return explodedPluginZip(id, version, requires, null);
    }

    /** 一份合法的解压目录形态插件包字节，可声明 PF4J {@code plugin.dependencies}。 */
    static byte[] explodedPluginZip(String id, String version, String requires, String dependencies) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("plugin.properties", props(id, version, requires, dependencies));
        entries.put("classes/", new byte[0]);
        entries.put("classes/Marker.class", "fake-class".getBytes(StandardCharsets.UTF_8));
        return zipBytes(entries);
    }

    private static byte[] props(String id, String version, String requires, String dependencies) {
        StringBuilder sb = new StringBuilder();
        sb.append("plugin.id=").append(id).append('\n');
        sb.append("plugin.version=").append(version).append('\n');
        sb.append("plugin.class=com.example.Plugin").append('\n');
        sb.append("pixiv.execution-mode=host-process-full-trust").append('\n');
        if (requires != null) {
            sb.append("plugin.requires=").append(requires).append('\n');
        }
        if (dependencies != null) {
            sb.append("plugin.dependencies=").append(dependencies).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] zipBytes(Map<String, byte[]> entries) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue());
                zos.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    /** 计算字节的 SHA-256 十六进制小写串。 */
    static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static SigningFixture signingFixture() {
        return SigningFixture.create("catalog-test-key");
    }

    static SigningFixture signingFixture(String keyId) {
        return SigningFixture.create(keyId);
    }

    static final class SigningFixture {

        private final String keyId;
        private final PrivateKey privateKey;
        private final String publicKeyBase64;

        private SigningFixture(String keyId, PrivateKey privateKey, String publicKeyBase64) {
            this.keyId = keyId;
            this.privateKey = privateKey;
            this.publicKeyBase64 = publicKeyBase64;
        }

        private static SigningFixture create(String keyId) {
            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance(SignatureMetadata.ED25519);
                KeyPair keyPair = generator.generateKeyPair();
                return new SigningFixture(
                        keyId,
                        keyPair.getPrivate(),
                        Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("无法生成 catalog 测试签名密钥", e);
            }
        }

        PluginCatalogProperties.TrustedKeyConfig trustedKeyConfig() {
            PluginCatalogProperties.TrustedKeyConfig config = new PluginCatalogProperties.TrustedKeyConfig();
            config.setKeyId(keyId);
            config.setAlgorithm(SignatureMetadata.ED25519);
            config.setPublicKey(publicKeyBase64);
            config.setState("ACTIVE");
            config.setPublisher("Catalog Test Publisher");
            config.setTrustLabel("Catalog Test Trust");
            return config;
        }

        SignatureMetadata artifactSignature(String pluginId, String version, byte[] artifactBytes) {
            byte[] sha256 = Hashing.sha256(artifactBytes);
            byte[] message = EnvelopeV1Codec.artifactMessage(SignatureMetadata.ED25519, keyId,
                    pluginId, version, artifactBytes.length, sha256);
            return metadata(sign(message));
        }

        byte[] manifestSignatureBytes(String repositoryId, byte[] manifestBytes) {
            byte[] sha256 = Hashing.sha256(manifestBytes);
            byte[] message = EnvelopeV1Codec.manifestMessage(repositoryId, manifestBytes.length, sha256);
            return signatureJson(metadata(sign(message))).getBytes(StandardCharsets.UTF_8);
        }

        String signatureJson(SignatureMetadata metadata) {
            return "{\"formatVersion\":" + metadata.formatVersion()
                    + ",\"algorithm\":\"" + metadata.algorithm() + "\""
                    + ",\"keyId\":\"" + metadata.keyId() + "\""
                    + ",\"value\":\"" + metadata.value() + "\"}";
        }

        private SignatureMetadata metadata(byte[] signature) {
            return new SignatureMetadata(
                    SignatureMetadata.FORMAT_VERSION,
                    SignatureMetadata.ED25519,
                    keyId,
                    Base64.getEncoder().encodeToString(signature));
        }

        private byte[] sign(byte[] message) {
            try {
                Signature signature = Signature.getInstance(SignatureMetadata.ED25519);
                signature.initSign(privateKey);
                signature.update(message);
                return signature.sign();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("无法生成 catalog 测试签名", e);
            }
        }
    }
}
