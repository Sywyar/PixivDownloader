package top.sywyar.pixivdownload.core.appconfig;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "archive")
public class ArchiveConfig {
    private volatile int expireMinutes = 60;
    private volatile int maxConcurrent = 10;

    public int getMaxConcurrent() {
        return Math.max(1, maxConcurrent);
    }
}
