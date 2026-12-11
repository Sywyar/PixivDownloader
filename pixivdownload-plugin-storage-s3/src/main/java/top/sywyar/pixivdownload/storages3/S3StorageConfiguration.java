package top.sywyar.pixivdownload.storages3;

import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.i18n.ResourceBundleMessageResolver;
import top.sywyar.pixivdownload.i18n.LocaleBundlePolicy;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import org.springframework.context.annotation.Bean;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.SdkHttpConfigurationOption;
import top.sywyar.pixivdownload.config.OutboundProxyEndpoint;
import top.sywyar.pixivdownload.config.OutboundProxySettings;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.*;
import top.sywyar.pixivdownload.plugin.api.storage.PluginMainDatabase;
import top.sywyar.pixivdownload.plugin.api.storage.PluginDatabase;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar;
import java.time.Clock;

@PluginManagedBean
@Configuration(proxyBeanMethods = false)
public class S3StorageConfiguration {
    @Bean(destroyMethod = "close")
    public S3Storage s3Storage(Environment env, PluginMainDatabase database, OutboundProxySettings proxySettings,
                               MessageResolver messages, LocaleBundlePolicy locales, PluginDatabase privateDatabase,
                               PluginRuntimeTaskRegistrar tasks, top.sywyar.pixivdownload.plugin.api.storage.RuntimePathProvider paths) {
        var clock = Clock.systemUTC();
        var storage = new S3Storage(() -> S3Target.configured(env), clients(env, proxySettings), database,
                ResourceBundleMessageResolver.of(messages, S3StoragePlugin.class.getClassLoader(), locales, "i18n.web.storage-s3"),
                new S3MultipartUploads(privateDatabase, clock), new S3StagingJournal(privateDatabase, clock),
                paths.dataDirectory().resolve("read-cache"),
                env.getProperty("storage-s3.cache-ttl-minutes", Integer.class, S3ReadCache.DEFAULT_TTL_MINUTES),
                () -> env.getProperty("storage-s3.verify-after-upload", Boolean.class, true));
        storage.startRecovery(tasks);
        return storage;
    }

    static S3Storage.Clients clients(Environment env, OutboundProxySettings proxySettings) {
        return target -> {
            String prefix = "storage-s3." + target.service();
            String access = env.getProperty(prefix + "-access-key", "");
            String secret = env.getProperty(prefix + "-secret-key", "");
            if (access.isBlank() || secret.isBlank()) throw new WorkStorageUnavailableException("s3", WorkStorageUnavailableException.Reason.MISSING_CREDENTIALS, null);
            return client(target, target.endpoint(env), access, secret, route(env, target, proxySettings));
        };
    }

    static Proxy route(Environment env, S3Target target, OutboundProxySettings settings) throws WorkStorageUnavailableException {
        String policy = env.getProperty("storage-s3." + target.service() + "-network-policy", "direct");
        boolean useProxy = switch (policy) {
            case "direct" -> false;
            case "global" -> settings.isEnabled();
            case "proxy" -> true;
            default -> throw new WorkStorageUnavailableException("s3", WorkStorageUnavailableException.Reason.CONFIGURATION, null);
        };
        if (!useProxy) return Proxy.NO_PROXY;
        try {
            var address = new OutboundProxyEndpoint(settings.getHost(), settings.getPort());
            return new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(address.hostName(), address.port()));
        } catch (IllegalArgumentException invalid) {
            throw new WorkStorageUnavailableException("s3", WorkStorageUnavailableException.Reason.CONFIGURATION, null);
        }
    }

    static S3Client client(S3Target target, S3Target.Endpoint endpoint, String access, String secret, Proxy route) {
        return S3Client.builder().endpointOverride(endpoint.uri()).region(target.service().equals("oss") ? Region.AWS_GLOBAL : Region.of(target.region()))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                .httpClientBuilder(defaults -> {
                    var options = defaults.merge(SdkHttpConfigurationOption.GLOBAL_HTTP_DEFAULTS);
                    // 显式传入 NO_PROXY，避免 JVM 的 ProxySelector 覆盖厂商的直连策略。
                    return new S3UploadTransport(UrlConnectionHttpClient.create(uri -> {
                        try {
                            var connection = (HttpURLConnection) uri.toURL().openConnection(route);
                            connection.setConnectTimeout(Math.toIntExact(options.get(SdkHttpConfigurationOption.CONNECTION_TIMEOUT).toMillis()));
                            connection.setReadTimeout(Math.toIntExact(options.get(SdkHttpConfigurationOption.READ_TIMEOUT).toMillis()));
                            return connection;
                        } catch (IOException failure) {
                            throw SdkClientException.create("Could not open the storage connection", failure);
                        }
                    }));
                })
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .serviceConfiguration(S3Configuration.builder().chunkedEncodingEnabled(false)
                        .pathStyleAccessEnabled(endpoint.pathStyle()).build()).build();
    }
}
