package top.sywyar.pixivdownload.core.pixiv;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import top.sywyar.pixivdownload.common.PixivRequestHeaders;
import top.sywyar.pixivdownload.config.OutboundTransportFailure;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Objects;

@Service
public class PixivImageDownloadService implements PixivImageDownloader {

    private final RestTemplate downloadRestTemplate;
    private final PixivCredentialRetry credentials;

    public PixivImageDownloadService(@Qualifier("pixivImageRestTemplate") RestTemplate downloadRestTemplate,
                                     PixivCredentialRetry credentials) {
        this.downloadRestTemplate = downloadRestTemplate;
        this.credentials = credentials;
    }

    @Override
    public boolean download(
            URI source,
            URI referer,
            Path target,
            String cookie,
            PixivImageTransferObserver observer
    ) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(observer, "observer");
        if (!isAllowedImageSource(source) || !isAllowedReferer(referer)) {
            return false;
        }
        return credentials.execute(source, cookie, candidate -> downloadOnce(source, referer, target, candidate, observer));
    }

    private boolean downloadOnce(URI source, URI referer, Path target, String cookie,
                                 PixivImageTransferObserver observer) throws IOException {
        long maximumBytes = Math.min(PixivImageTransferObserver.MAX_IMAGE_BYTES, observer.maximumBytes());
        if (maximumBytes <= 0) {
            throw new IOException("Pixiv image transfer byte limit exhausted");
        }

        observer.checkCancelled();
        Path parent = target.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            observer.checkCancelled();
            Boolean downloaded = downloadRestTemplate.execute(
                    source,
                    HttpMethod.GET,
                    request -> PixivRequestHeaders.applyImage(request.getHeaders(), referer.toString(), cookie),
                    response -> {
                        observer.checkCancelled();
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            if (response.getStatusCode().value() == 401 || response.getStatusCode().value() == 429)
                                rejectCredentialStatus(response.getStatusCode().value(), response.getHeaders().getFirst("Retry-After"));
                            return Boolean.FALSE;
                        }
                        long contentLength = response.getHeaders().getContentLength();
                        if (contentLength > maximumBytes) {
                            throw new IOException("Pixiv image exceeds the transfer byte limit");
                        }
                        observer.onContentType(response.getHeaders().getFirst("Content-Type"));
                        observer.onContentLength(contentLength > 0 ? contentLength : 0);
                        observer.onBytesTransferred(0);
                        transfer(response.getBody(), target, maximumBytes, observer);
                        return Boolean.TRUE;
                    });
            return Boolean.TRUE.equals(downloaded);
        } catch (HttpStatusCodeException e) {
            rejectCredentialStatus(e.getStatusCode().value(), e.getResponseHeaders() == null ? null
                    : e.getResponseHeaders().getFirst("Retry-After"));
            return false;
        } catch (RestClientException e) {
            throw new PixivImageTransferException(OutboundTransportFailure.from(e));
        }
    }

    private static void rejectCredentialStatus(int status, String retryAfter) {
        if (top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials.current() != null
                && (status == 401 || status == 429))
            throw new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, status,
                    PixivCredentialRetry.retryAfter(retryAfter, java.time.Clock.systemUTC()));
    }

    private static boolean isAllowedImageSource(URI source) {
        if (source == null) {
            return false;
        }
        String host = source.getHost();
        return "https".equalsIgnoreCase(source.getScheme())
                && host != null
                && host.toLowerCase(Locale.ROOT).endsWith(".pximg.net")
                && source.getUserInfo() == null
                && source.getFragment() == null
                && (source.getPort() == -1 || source.getPort() == 443);
    }

    private static boolean isAllowedReferer(URI referer) {
        return referer != null
                && "https".equalsIgnoreCase(referer.getScheme())
                && "www.pixiv.net".equalsIgnoreCase(referer.getHost())
                && referer.getUserInfo() == null
                && referer.getFragment() == null
                && (referer.getPort() == -1 || referer.getPort() == 443);
    }

    private static void transfer(
            InputStream inputStream,
            Path target,
            long maximumBytes,
            PixivImageTransferObserver observer
    ) throws IOException {
        Path partial = target.resolveSibling(target.getFileName() + ".part");
        try {
            copy(inputStream, partial, maximumBytes, observer);
            observer.checkCancelled();
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(partial);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private static void copy(
            InputStream inputStream,
            Path partial,
            long maximumBytes,
            PixivImageTransferObserver observer
    ) throws IOException {
        try (InputStream in = inputStream;
             OutputStream out = Files.newOutputStream(partial)) {
            byte[] buffer = new byte[8192];
            int read;
            long transferred = 0;
            while ((read = in.read(buffer, 0,
                    (int) Math.min(buffer.length, maximumBytes - transferred + 1))) != -1) {
                observer.checkCancelled();
                if (read > maximumBytes - transferred) {
                    throw new IOException("Pixiv image exceeds the transfer byte limit");
                }
                out.write(buffer, 0, read);
                transferred += read;
                observer.onBytesTransferred(transferred);
            }
        }
    }
}
