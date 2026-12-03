package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpOutputMessage;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.ResourceRegionHttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Keep a single provider invocation open while a video or other single-range response is written. */
@Configuration(proxyBeanMethods = false)
public class StoredWorkRangeConfiguration implements WebMvcConfigurer {
    @Override public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
        builder.configureMessageConvertersList(converters -> converters.replaceAll(converter ->
                converter.getClass() == ResourceRegionHttpMessageConverter.class ? new RangeConverter() : converter));
    }

    static final class RangeConverter extends ResourceRegionHttpMessageConverter {
        @Override protected void writeResourceRegion(ResourceRegion region, HttpOutputMessage response) throws IOException {
            if (!(region.getResource() instanceof StoredWorkResource work)) {
                super.writeResourceRegion(region, response);
                return;
            }
            long start = region.getPosition();
            long count = Math.min(region.getCount(), work.contentLength() - start);
            response.getHeaders().set(HttpHeaders.CONTENT_RANGE,
                    "bytes " + start + "-" + (start + count - 1) + "/" + work.contentLength());
            response.getHeaders().setContentLength(count);
            work.transfer(start, count, response.getBody());
        }
    }
}
