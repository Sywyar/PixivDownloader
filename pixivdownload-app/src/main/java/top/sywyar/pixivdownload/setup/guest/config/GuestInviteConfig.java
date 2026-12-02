package top.sywyar.pixivdownload.setup.guest.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 邀请访客（持有 {@code pixiv_invite_token} 会话）的限流配置。
 *
 * <p>这些限制只作用于已验证的邀请访客。
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "guest-invite")
public class GuestInviteConfig {

    /** 邀请访客每邀请码每分钟最大 API 请求次数（0 = 不限制） */
    private volatile int requestLimitMinute = 300;

    /** 邀请访客每邀请码每分钟最大静态资源请求次数（0 = 不限制） */
    private volatile int staticResourceRequestLimitMinute = 1200;

    /** 邀请访客每邀请码每分钟最大在线 TTS（语音合成）请求次数（0 = 不限制） */
    private volatile int ttsRequestLimitMinute = 30;

}
