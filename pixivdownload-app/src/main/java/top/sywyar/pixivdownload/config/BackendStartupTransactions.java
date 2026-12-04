package top.sywyar.pixivdownload.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.DependsOn;
import top.sywyar.pixivdownload.core.db.pathprefix.ArtworkPathPrefixRepair;
import top.sywyar.pixivdownload.gui.BackendLifecycleManager;

/** Runs after singleton file recovery and before plugin, scheduler and web lifecycles start. */
@Slf4j
@Component
@DependsOn("stagedFileDeletion")
public final class BackendStartupTransactions implements SmartInitializingSingleton {
    private final ArtworkPathPrefixRepair prefixes;

    public BackendStartupTransactions(ArtworkPathPrefixRepair prefixes) {
        this.prefixes = prefixes;
    }

    @Override
    public void afterSingletonsInstantiated() {
        BackendLifecycleManager.beginStartupTransactions();
        int removed = prefixes.runOnce();
        if (removed > 0) log.info("Repaired {} work directory prefixes", removed);
    }
}
