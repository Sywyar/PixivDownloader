package top.sywyar.pixivdownload.schedule.batch;

import io.swagger.v3.oas.annotations.media.Schema;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityOwner;
import top.sywyar.pixivdownload.plugin.api.schedule.work.*;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable;
import java.util.*;
import static top.sywyar.pixivdownload.schedule.batch.ManualBatchService.*;

/** 自动提交组的只读 HTTP 投影。 */
public final class PacketGroups {
    private PacketGroups() {}

    public record Page(boolean paused, @HttpApiNullable PauseReason pauseReason, PacketStore.Settings settings,
                       int offset, int total, List<Row> rows, List<View> candidates, boolean downloading,
                       @Schema(pattern = "^[0-9a-f]{64}$") String candidateSnapshot,
                       @Schema(pattern = "^[0-9a-f]{64}$") String submittedSnapshot, Attention attention, int waiting, long activeWorks,
                       int maxCapacity, @HttpApiNullable Integer capacityUsed) {}
    public record Row(UUID id, boolean autoGroup, int packetCount, @HttpApiNullable String memberSnapshot,
                      String name, String sourceType, long createdTime,
                      State state, long total, long completed, long skipped, long failed, long cancelled, long paused,
                      long active, long pending, Map<String, Long> completedByType, boolean canResume,
                      long retryableFailed, boolean needsCredentials, List<String> codes, @HttpApiNullable View packet) {}
    public record Members(int offset, int total, List<View> packets) {}
    public record Works(int offset, int total, List<Item> items, @HttpApiNullable Item offPageActiveWork, List<View> packets,
                        @HttpApiNullable ExportInfo exportInfo) {}
    public record Item(UUID packetId, ScheduledWorkKey key, String status,
                       @HttpApiNullable ScheduledWorkPresentation presentation, @HttpApiNullable ScheduleCapabilityOwner workExecutorOwner,
                       @HttpApiNullable Long workExecutorPublicationId, @HttpApiNullable ScheduledWorkResult result,
                       @HttpApiNullable String message) {}
    public record Applied(int applied, int skipped) {}
    enum Action { PAUSE, RESUME, CANCEL, RETRY, DELETE }

    static String memberSnapshot(java.util.stream.Stream<UUID> members) {
        var ids = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        members.forEach(id -> ids.add(id.toString()));
        return PacketSelection.hash(ids);
    }

    static Row row(List<View> members, long retryableFailed, boolean needsCredentials) {
        var first = members.stream().min(Comparator.comparingLong(View::createdTime)).orElseThrow();
        long total = 0, completed = 0, skipped = 0, failed = 0, cancelled = 0, paused = 0, active = 0, pending = 0;
        var byType = new TreeMap<String, Long>();
        boolean resume = false;
        var codes = new LinkedHashSet<String>();
        var states = EnumSet.noneOf(State.class);
        for (var v : members) {
            total += v.total(); completed += v.completed(); skipped += v.skipped(); failed += v.failed();
            cancelled += v.cancelled(); paused += v.paused(); active += v.active(); pending += v.pending();
            v.completedByType().forEach((key, count) -> byType.merge(key, count, Long::sum));
            resume |= v.canResume();
            states.add(v.state());
            if (v.code() != null && !v.code().isBlank()) codes.add(v.code());
        }
        return new Row(first.autoSubmitted() ? first.submissionGroup() : first.id(), first.autoSubmitted(), members.size(),
                first.autoSubmitted() ? memberSnapshot(members.stream().map(View::id)) : null,
                first.name(), first.sourceType(), first.createdTime(), state(states), total, completed, skipped, failed,
                cancelled, paused, active, pending, byType, resume, retryableFailed, needsCredentials,
                List.copyOf(codes), members.size() == 1 ? first : null);
    }

    private static State state(Set<State> states) {
        if (states.contains(State.RUNNING) || states.contains(State.PAUSING) || states.contains(State.CANCELLING)) return State.RUNNING;
        if (states.contains(State.QUEUED) || states.contains(State.RETRY_LATER)) return State.QUEUED;
        for (var state : List.of(State.SUSPENDED, State.FAILED, State.PAUSED)) if (states.contains(state)) return state;
        return states.size() == 1 && states.contains(State.CANCELLED) ? State.CANCELLED : State.COMPLETED;
    }

    static Item item(UUID packet, top.sywyar.pixivdownload.schedule.ScheduleRunQueue.Item work) {
        return new Item(packet, work.key(), work.status(), work.presentation(), work.workExecutorOwner(),
                work.workExecutorPublicationId(), work.result(), work.message());
    }

    static void append(List<Item> result, UUID packet, Items page) {
        var items = new LinkedHashMap<ScheduledWorkKey, Item>();
        for (var i : page.items()) items.put(i.key(), item(packet, i));
        for (var i : page.undiscoveredWorks()) items.put(i.key(), new Item(packet, i.key(), i.status(), null, null, null, null, null));
        if (page.workOrder().isEmpty()) result.addAll(items.values());
        else page.workOrder().forEach(key -> result.add(items.get(key)));
    }
}
