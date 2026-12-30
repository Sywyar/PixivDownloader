package top.sywyar.pixivdownload.schedule;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.DisplayName;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.*;

@DisplayName("宿主调度和通用下载边界")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScheduleHostDependencyGuardTest {
    private final JavaClasses productionClasses = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("top.sywyar.pixivdownload.schedule", "top.sywyar.pixivdownload.core.download.web");

    @Test
    @DisplayName("schedule 宿主不得依赖 novel 插件包")
    void scheduleDoesNotDependOnNovelPlugin() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.schedule..")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.novel..")
                .because("计划任务宿主只能经 plugin-api ScheduledWorkExecutor 契约派发小说作品，不得 import novel 包")
                .check(productionClasses);
    }

    @Test
    @DisplayName("通用 schedule 宿主不得依赖下载工作台实现")
    void scheduleHostDoesNotDependOnConcreteWorkbenchSchedulePolicy() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.schedule..")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.download..")
                .because("调度宿主只能经稳定契约接收来源、凭证、风险与持久化贡献")
                .check(productionClasses);
    }

    @Test
    @DisplayName("计划任务宿主 Bean 不得直连核心计划任务数据实现层")
    void scheduleEngineBeansMustNotAccessCoreScheduleImplDirectly() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.schedule..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "top.sywyar.pixivdownload.core.schedule.db..",
                        "javax.sql..", "java.sql..",
                        "org.springframework.jdbc..",
                        "org.apache.ibatis..")
                .because("scheduled_tasks / scheduled_task_pending 是核心 owned schema，调度壳只能经 core.schedule 语义 Store/API")
                .check(productionClasses);
    }

    @Test
    @DisplayName("下载队列控制器不得直接依赖具体作品类型下载服务")
    void downloadQueueControllerDoesNotDependOnConcreteDownloadServices() {
        noClasses()
                .that().haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.core.download.web.DownloadQueueController")
                .should().dependOnClassesThat(new DescribedPredicate<JavaClass>("concrete download service") {
                    public boolean test(JavaClass type) { return type.getPackageName().startsWith("top.sywyar.pixivdownload.download") || type.getPackageName().startsWith("top.sywyar.pixivdownload.novel.download"); }
                })
                .because("下载队列控制器的跨类型取消 / 清空只能经稳定 DownloadControlPlane")
                .check(productionClasses);
    }

    @Test
    @DisplayName("计划任务宿主只通过 plugin-api 稳定端口访问能力")
    void scheduleHostUsesStableCapabilityAccess() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.schedule..")
                .should().dependOnClassesThat(new DescribedPredicate<JavaClass>("registry implementation") {
                    public boolean test(JavaClass type) { return type.getPackageName().startsWith("top.sywyar.pixivdownload.core.schedule.capability"); }
                })
                .because("调度编排继续通过稳定 capability 端口取得插件能力")
                .check(productionClasses);

        classes()
                .that().haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.schedule.ScheduleHostConfiguration")
                .should().dependOnClassesThat()
                .haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityAccess")
                .because("宿主配置必须注入稳定计划能力访问端口")
                .check(productionClasses);

        classes()
                .that().haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.schedule.execution.ScheduleExecutionEngine")
                .should().dependOnClassesThat()
                .haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityAccess")
                .because("执行引擎必须通过稳定端口取得 planning 与 execution lease")
                .check(productionClasses);
    }
}
