package top.sywyar.pixivdownload.stats;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;

/**
 * 统计仪表盘的只读聚合接口。浏览器访问 {@code /api/stats/**} 需要管理员会话。
 * <p>
 * {@code @RestController} 仅供 Spring MVC handler 检测；Bean 本身被
 * {@code @PluginManagedBean} 排除出根包扫描，由 {@link StatsPluginConfiguration} 提供。
 */
@PluginManagedBean
@HttpApiGroup("gallery-tools-duplicates")
@RestController
@RequestMapping("/api/stats")
@RequiredArgsConstructor
public class StatsController {

    private final StatsService statsService;

    @GetMapping("/dashboard")
    public StatsDto.Dashboard dashboard(
            @RequestParam(required = false, defaultValue = "0") int topAuthors,
            @RequestParam(required = false, defaultValue = "0") int topTags) {
        return statsService.dashboard(topAuthors, topTags);
    }
}
