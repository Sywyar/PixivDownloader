package top.sywyar.pixivdownload.storages3;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.convert.ConversionException;
import org.springframework.core.env.Environment;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;

/** The durable location contains public addressing information only. */
record S3Target(String service, String region, String bucket) {
    static final String SCHEME = "s3";
    static final URI SELECTOR = URI.create(SCHEME + "://" + S3StoragePlugin.ID);
    S3Target {
        if (!Set.of("aws", "oss").contains(service) || !region.matches("[a-z][a-z0-9-]{1,40}"))
            throw new IllegalArgumentException("Invalid S3 service or region");
        if (!(service.equals("aws") ? bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]") && !bucket.contains("..")
                && !bucket.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+") : bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")))
            throw new IllegalArgumentException("Invalid bucket name for the selected service");
    }

    static String defaultRegion(String service) {
        return service.equals("oss") ? "cn-hangzhou" : "us-east-1";
    }

    static S3Target configured(Environment env) {
        String service = env.getProperty("storage-s3.service", "aws");
        return new S3Target(service, env.getProperty("storage-s3.region", defaultRegion(service)),
                env.getProperty("storage-s3.bucket", ""));
    }

    URI location() { return URI.create(SELECTOR + "/" + service + "/" + region + "/" + bucket); }

    static S3Target resolve(URI uri) throws IOException {
        String[] parts = uri.getPath().split("/", -1);
        try {
            if (parts.length == 4) {
                var target = new S3Target(parts[1], parts[2], parts[3]);
                if (target.location().equals(uri)) return target;
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid registered S3 location", invalid);
        }
        throw new IOException("Invalid registered S3 location");
    }

    record Endpoint(URI uri, boolean pathStyle) {}

    Endpoint endpoint(Environment env) throws WorkStorageUnavailableException {
        try {
            if (service.equals("oss")) {
                boolean internal = env.getProperty("storage-s3.oss-internal", Boolean.class, false);
                return new Endpoint(URI.create("https://s3.oss-" + region + (internal ? "-internal" : "") + ".aliyuncs.com"), false);
            }
            String domain = region.startsWith("cn-") ? ".amazonaws.com.cn" : ".amazonaws.com";
            if (!env.getProperty("storage-s3.aws-vpc", Boolean.class, false)) {
                return new Endpoint(URI.create("https://s3." + region + domain), bucket.contains("."));
            }
            String dns = env.getProperty("storage-s3.aws-vpc-dns", "").strip().toLowerCase(Locale.ROOT);
            if (dns.startsWith("*.")) dns = dns.substring(2);
            else if (dns.startsWith("bucket.")) dns = dns.substring("bucket.".length());
            String suffix = ".s3." + region + ".vpce" + domain;
            if (dns.endsWith(suffix) && dns.substring(0, dns.length() - suffix.length()).matches("vpce-[a-z0-9-]+[a-z0-9]")) {
                URI endpoint = URI.create("https://bucket." + dns);
                if (endpoint.getHost() != null) return new Endpoint(endpoint, true);
            }
        } catch (ConversionException invalid) {
            // 手工配置中无法解析的开关也属于存储配置错误。
        }
        throw new WorkStorageUnavailableException(SCHEME, WorkStorageUnavailableException.Reason.CONFIGURATION, null);
    }
}
