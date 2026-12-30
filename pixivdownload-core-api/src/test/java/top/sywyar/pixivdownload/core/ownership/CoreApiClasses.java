package top.sywyar.pixivdownload.core.ownership;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import top.sywyar.pixivdownload.config.DebugSettings;

/** 两项守卫在同一测试 JVM 中只解析一次本模块生产输出。测试依赖可以拥有相同的包前缀。 */
final class CoreApiClasses {
    static final JavaClasses CLASSES = new ClassFileImporter()
            .importUrl(DebugSettings.class.getProtectionDomain().getCodeSource().getLocation());

    private CoreApiClasses() {}
}
