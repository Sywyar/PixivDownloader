package top.sywyar.pixivdownload.config;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.task.ThreadPoolTaskExecutorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.context.request.async.DeferredResultProcessingInterceptor;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.appconfig.ArchiveConfig;
import top.sywyar.pixivdownload.core.download.InteractiveDownloadExecutionLane;

// proxyTargetClass = true：强制 @Async 走 CGLIB 子类代理。否则当被代理的 @Async bean
// 带 @Async 的 Bean 实现接口时，Spring 默认可能退化为 JDK 动态代理；这里统一使用 CGLIB，保证具体类型注入稳定。
@Configuration
@EnableAsync(proxyTargetClass = true)
@EnableScheduling
public class AsyncConfig implements WebMvcConfigurer {

    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        configurer.registerDeferredResultInterceptors(new DeferredResultProcessingInterceptor() {
            @Override
            public <T> boolean handleTimeout(NativeWebRequest request, DeferredResult<T> result) {
                var response = request.getNativeResponse(HttpServletResponse.class);
                if (response == null || !response.isCommitted()) return true;
                String type = response.getContentType();
                if (type == null || !MediaType.TEXT_EVENT_STREAM_VALUE.equalsIgnoreCase(type.split(";", 2)[0].trim())) return true;
                // 此时订阅方的超时回调已执行，已发出的事件流只能结束。
                result.setResult(null);
                return false;
            }
        });
    }

    private static final int DOWNLOAD_QUEUE_CAPACITY = 100;

    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(5);
        scheduler.setThreadNamePrefix("app-scheduler-");
        // 核心延迟任务取消后立即移除队列句柄，避免宿主调度队列继续持有已失效的 Runnable。
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    /**
     * 通用默认线程池。
     * <p>
     * 一旦本类定义了任何 {@link TaskExecutor}（{@code Executor}）类型的 bean，Spring Boot 的
     * {@code TaskExecutionAutoConfiguration#applicationTaskExecutor}（{@code @ConditionalOnMissingBean(Executor.class)}）
     * 就不会再自动创建。而 Spring MVC 异步支持（SseEmitter 流式进度推送）和无限定符的 {@code @Async}
     * 都依赖名为 {@code applicationTaskExecutor} 的默认执行器，因此这里显式重建它并标记 {@link Primary}：
     * <ul>
     *   <li>Spring MVC 按 bean 名 {@code applicationTaskExecutor} 取它作为异步请求执行器；</li>
     *   <li>无限定符 {@code @Async}（移动记录 / JSON 迁移 / 配额清理 / 邀请）按 {@code @Primary} 解析到它，
     *       而不是退化成每次新建的 {@code SimpleAsyncTaskExecutor}。</li>
     * </ul>
     * 下面两个带名字的专用重任务池通过显式 {@code @Async("...")} 限定符使用，不受 {@code @Primary} 影响。
     */
    @Bean("applicationTaskExecutor")
    @Primary
    public ThreadPoolTaskExecutor applicationTaskExecutor(ThreadPoolTaskExecutorBuilder builder) {
        return builder.threadNamePrefix("task-").build();
    }

    /**
     * 图片 / 作品下载专用线程池，并发上限由 {@code download.max-concurrent} 控制。
     * 与归档打包等其它重任务各自隔离，互不抢线程；轻量 {@code @Async}
     * （移动记录 / JSON 迁移 / 配额清理 / 邀请）仍走默认 {@code applicationTaskExecutor}。
     * 线程数在启动时确定，修改配置后需重启。
     */
    @Bean("downloadTaskExecutor")
    public TaskExecutor downloadTaskExecutor(DownloadConfig downloadConfig) {
        ThreadPoolTaskExecutor executor = fixedPool(downloadConfig.getMaxConcurrent(), "pixiv-download-");
        executor.setQueueCapacity(DOWNLOAD_QUEUE_CAPACITY);
        executor.initialize();
        return executor;
    }

    /**
     * 向外置下载能力暴露窄执行语义，隐藏宿主线程池 Bean 名与 Spring 执行器类型。
     */
    @Bean
    public InteractiveDownloadExecutionLane interactiveDownloadExecutionLane(
            @Qualifier("downloadTaskExecutor") TaskExecutor downloadTaskExecutor) {
        return downloadTaskExecutor::execute;
    }

    /** 管理员归档打包专用线程池，并发上限由 {@code archive.max-concurrent} 控制。 */
    @Bean("archiveTaskExecutor")
    public TaskExecutor archiveTaskExecutor(ArchiveConfig archiveConfig) {
        ThreadPoolTaskExecutor executor = fixedPool(
                archiveConfig.getMaxConcurrent(), "pixiv-archive-");
        executor.initialize();
        return executor;
    }

    /**
     * 配置固定大小线程池；调用方必须先设置自己的队列策略，再初始化执行器。
     */
    private static ThreadPoolTaskExecutor fixedPool(int concurrency, String threadNamePrefix) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(concurrency);
        executor.setMaxPoolSize(concurrency);
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        return executor;
    }
}
