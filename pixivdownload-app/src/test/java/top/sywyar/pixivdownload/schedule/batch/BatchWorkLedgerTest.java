package top.sywyar.pixivdownload.schedule.batch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityOwner;
import top.sywyar.pixivdownload.plugin.api.schedule.work.*;
import top.sywyar.pixivdownload.schedule.ScheduleRunQueue;
import top.sywyar.pixivdownload.schedule.persistence.ScheduleWorkPersistenceCodec;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

@DisplayName("手动批次完整账本与重试边界")
class BatchWorkLedgerTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final ScheduleCapabilityOwner owner = new ScheduleCapabilityOwner("fixture", "fixture", 1);

    private ScheduledWork work(String id, String payload) {
        return new ScheduledWork(new ScheduledWorkKey("fixture", id), "fixture.payload", 1, payload, null, List.of());
    }

    @Test
    @DisplayName("重新开始保留成功与失败，重试只携失败作品的完整载荷")
    void retainsResultsAndRetriesFailuresOnly() {
        var ledger = new BatchWorkLedger(json, java.util.UUID.randomUUID(), org.mockito.Mockito.mock(PacketStore.class), item -> {});
        var run = ledger.begin(1);
        var good = work("good", "{\"value\":1}");
        var bad = work("bad", "{\"value\":2}");
        run.discovered(good, owner, 1);
        run.discovered(bad, owner, 1);
        run.markResult(good.key(), ScheduledWorkResult.completed(), ScheduleRunQueue.STATUS_DOWNLOADED, null);
        run.mark(bad.key(), ScheduleRunQueue.STATUS_FAILED, "fixture.retry");
        assertThat(ledger.begin(1)).isSameAs(run);
        assertThat(run.alreadyResolved(good.key())).isTrue();
        assertThat(run.alreadyResolved(bad.key())).isFalse();
        var retries = ledger.retryRows(1, new ScheduleWorkPersistenceCodec(json), java.util.Map.of());
        assertThat(retries).singleElement().satisfies(row -> {
            assertThat(row.pending().workId()).isEqualTo("bad");
            assertThat(row.pending().payloadJson()).isEqualTo(bad.payloadJson());
            assertThat(row.pending().attempts()).isZero();
            assertThat(row.item().status()).isEqualTo(ScheduleRunQueue.STATUS_PENDING);
        });
        run.markResult(bad.key(), ScheduledWorkResult.completed(), ScheduleRunQueue.STATUS_DOWNLOADED, null);
        assertThat(ledger.retryRows(1, new ScheduleWorkPersistenceCodec(json), java.util.Map.of())).isEmpty();
        assertThat(run.snapshot()).hasSize(2);
    }

    @Test
    @DisplayName("每个作品状态只计入一类，内存账本与落库统计口径一致，取消只改未得到结果的作品")
    void countsEveryStatusOnceAndCancelKeepsResults() {
        var ledger = new BatchWorkLedger(json, java.util.UUID.randomUUID(), org.mockito.Mockito.mock(PacketStore.class), item -> {});
        var run = ledger.begin(1);
        var statuses = List.of(ScheduleRunQueue.STATUS_DOWNLOADED, ScheduleRunQueue.STATUS_SKIPPED_DOWNLOADED,
                ScheduleRunQueue.STATUS_SKIPPED_FILTER, ScheduleRunQueue.STATUS_FAILED, ScheduleRunQueue.STATUS_CANCELLED,
                ScheduleRunQueue.STATUS_PAUSED, "held", "running", "cancelling", ScheduleRunQueue.STATUS_PENDING, "removed");
        var stored = new java.util.HashMap<String, Long>();
        for (String status : statuses) {
            var work = work(status, "{}");
            run.discovered(work, owner, 1);
            if (!status.equals(ScheduleRunQueue.STATUS_PENDING)) run.mark(work.key(), status, null);
            stored.merge(status, 1L, Long::sum);
        }
        var expected = new BatchWorkLedger.Counts(statuses.size(), 1, 1, 2, 1, 1, 2, 2, 1, java.util.Map.of("fixture", 1L));
        assertThat(ledger.counts()).isEqualTo(expected);
        assertThat(expected.total()).isEqualTo(statuses.size() - 1);
        assertThat(expected.retriesQueued(1).slots()).isEqualTo(statuses.size());
        assertThat(BatchWorkLedger.storedCounts(stored, java.util.Map.of("fixture", 1L))).isEqualTo(expected);
        assertThat(ledger.retryRows(1, new ScheduleWorkPersistenceCodec(json), java.util.Map.of()))
                .extracting(row -> row.pending().workId()).containsExactly(ScheduleRunQueue.STATUS_FAILED);

        ledger.cancelRemaining();
        var cancelled = ledger.counts();
        assertThat(cancelled.completed()).isOne();
        assertThat(cancelled.skipped()).isEqualTo(2);
        assertThat(cancelled.failed()).isOne();
        assertThat(cancelled.cancelled()).isEqualTo(6);
        assertThat(cancelled.remaining()).isFalse();
    }

    @Test
    @DisplayName("已开始的作品不能暂停，只能取消")
    void startedWorkCanOnlyBeCancelled() {
        var ledger = new BatchWorkLedger(json, java.util.UUID.randomUUID(), org.mockito.Mockito.mock(PacketStore.class), item -> {});
        var run = ledger.begin(1);
        var started = work("started", "{}");
        var waiting = work("waiting", "{}");
        run.discovered(started, owner, 1);
        run.discovered(waiting, owner, 1);
        run.dispatched(started.key(), owner, 1);
        assertThatThrownBy(() -> ledger.pauseWork(started.key())).hasMessage("batch.work-started");
        assertThat(ledger.pauseWork(waiting.key())).isTrue();
        assertThat(ledger.item(waiting.key()).status()).isEqualTo("held");
        assertThat(ledger.cancelWork(started.key())).isTrue();
        assertThat(ledger.item(started.key()).status()).isEqualTo("cancelling");
        assertThat(run.workCancelled(started.key())).isTrue();
    }

    @Test
    @DisplayName("累计超限拒绝新作品且不截断已接纳条目，已接纳作品仍可结算")
    void capacityRejectsBeforeAdmissionAndPreservesResults() {
        var ledger = new BatchWorkLedger(json, java.util.UUID.randomUUID(), org.mockito.Mockito.mock(PacketStore.class), item -> {});
        var run = ledger.begin(1);
        String payload = "{\"text\":\"" + "x".repeat(900_000) + "\"}";
        int accepted = 0;
        for (int i = 0; i < 100; i++) {
            try { run.discovered(work("item-" + i, payload), owner, 1); accepted++; }
            catch (BatchWorkLedger.CapacityExceeded expected) { break; }
        }
        assertThat(accepted).isBetween(1, 99);
        assertThat(ledger.capacityExceeded()).isTrue();
        assertThat(run.truncated()).isFalse();
        assertThat(run.snapshot()).hasSize(accepted);
        var first = run.snapshot().getFirst().key();
        run.markResult(first, ScheduledWorkResult.completed(), ScheduleRunQueue.STATUS_DOWNLOADED, null);
        assertThat(run.alreadyResolved(first)).isTrue();
        assertThat(run.snapshot()).hasSize(accepted);
    }
}
