package top.sywyar.pixivdownload.schedule.batch;

import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledCancellation;
import top.sywyar.pixivdownload.schedule.execution.ScheduleWorkAdmission;
import top.sywyar.pixivdownload.schedule.execution.ScheduleWorkConcurrencyLimiter;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

class PacketAdmissionTest {
    private final ScheduleWorkConcurrencyLimiter executors = new ScheduleWorkConcurrencyLimiter();
    private final PacketAdmission admission = new PacketAdmission(executors);
    private final ScheduledCancellation live = () -> false;

    private CompletableFuture<ScheduleWorkAdmission.Permit> waitForSlot(long id, String type, int cap) throws InterruptedException {
        var granted = new CompletableFuture<ScheduleWorkAdmission.Permit>();
        var thread = Thread.startVirtualThread(() -> {
            try { granted.complete(admission.acquire(id, type, cap, live)); }
            catch (Exception failure) { granted.completeExceptionally(failure); }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!granted.isDone() && thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline)
            Thread.sleep(1);
        return granted;
    }

    @Test void raisesCapacityLiveAndServesOldestReadyPacketFirst() throws Exception {
        admission.settings(new PacketStore.Settings(1, 300_000));
        for (long id : new long[]{1, 2, 3}) admission.register(id, id);
        try (var first = admission.acquire(1, "art", 3, live)) {
            var later = waitForSlot(3, "art", 3);
            var earlier = waitForSlot(2, "art", 3);
            assertThat(later).isNotDone();
            assertThat(earlier).isNotDone();
            admission.settings(new PacketStore.Settings(2, 0));
            try (var second = earlier.get(5, TimeUnit.SECONDS)) {
                assertThat(later).isNotDone();
                admission.settings(new PacketStore.Settings(1, 0));
            }
            assertThat(later).isNotDone();
            first.close();
            later.get(5, TimeUnit.SECONDS).close();
        }
    }

    @Test void aBusyScheduledExecutorLeavesOtherReadyTypesEligible() throws Exception {
        admission.register(1, 1);
        admission.register(2, 2);
        try (var scheduled = executors.acquire("art", 1, live)) {
            var artwork = waitForSlot(1, "art", 1);
            assertThat(artwork).isNotDone();
            waitForSlot(2, "novel", 2).get(5, TimeUnit.SECONDS).close();
            scheduled.close();
            artwork.get(5, TimeUnit.SECONDS).close();
        }
    }
}
