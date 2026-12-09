package top.sywyar.pixivdownload.gui.config;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageMigration;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StorageMigrationControllerTest {
    private static final String ROOT = "/api/settings/storage/migrations";

    @Test void previewIsReadOnlyAndCancellationTargetsOnlyTheConfirmedExecution() throws Exception {
        var migration = mock(WorkStorageMigration.class);
        var sources = java.util.List.of(new WorkStorageMigration.Source("fixture://old/location", 6),
                new WorkStorageMigration.Source("file:/", 3));
        when(migration.preview()).thenReturn(new WorkStorageMigration.Plan("fixture://store/location", 4, 9, 1, sources));
        when(migration.preview(any())).thenReturn(new WorkStorageMigration.Plan("fixture://store/location", 4, 9, 1, sources));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(migration.migrate(anyString(), any(), any())).thenAnswer(call -> {
            BooleanSupplier cancelled = call.getArgument(1);
            BiConsumer<Long, Long> progress = call.getArgument(2);
            progress.accept(1L, 2L);
            new top.sywyar.pixivdownload.core.download.DownloadStepProgress("common", "storage.migration.copy-source", null,
                    top.sywyar.pixivdownload.core.download.DownloadStepProgress.Unit.BYTES, 128, 256).report();
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            assertTrue(cancelled.getAsBoolean());
            throw new CancellationException();
        });
        var jobs = new StorageMigrationJobs(migration, (namespace, locale, key) -> java.util.Optional.of("Measured step"));
        var mvc = MockMvcBuilders.standaloneSetup(new StorageMigrationController(jobs, TestI18nBeans.appMessages())).build();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StorageMigrationJobs.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            mvc.perform(get(ROOT)).andExpect(status().isNoContent());
            var preview = mvc.perform(post("/api/settings/storage/migration-previews")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.pendingCleanup").value(1))
                    .andExpect(jsonPath("$.sources[0].location").value("fixture://old/location"))
                    .andExpect(jsonPath("$.sources[0].files").value(6))
                    .andExpect(jsonPath("$.sources[1].location").value("file:/")).andReturn();
            var token = tools.jackson.databind.json.JsonMapper.shared().readTree(preview.getResponse().getContentAsByteArray()).path("token").asString();
            verify(migration, never()).migrate(anyString(), any(), any());
            var start = mvc.perform(post(ROOT).param("token", token)).andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.state").value("RUNNING")).andReturn();
            String location = start.getResponse().getHeader("Location");
            assertNotNull(location);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            mvc.perform(post(ROOT).param("token", token)).andExpect(status().isConflict());
            mvc.perform(post(ROOT + "/" + UUID.randomUUID() + "/cancel")).andExpect(status().isNotFound());
            mvc.perform(get(location)).andExpect(jsonPath("$.files").value(2)).andExpect(jsonPath("$.totalWorks").value(4))
                    .andExpect(jsonPath("$.step.label").value("Measured step")).andExpect(jsonPath("$.step.completed").value(128));
            mvc.perform(post(location + "/cancel")).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CANCELLING"));
            release.countDown();
            jobs.close();
            mvc.perform(get(location)).andExpect(jsonPath("$.state").value("CANCELLED"));
            String execution = location.substring(location.lastIndexOf('/') + 1);
            var logged = events.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
            org.assertj.core.api.Assertions.assertThat(logged).anyMatch(line -> line.contains("ACCEPTED id=" + execution) && line.contains("sources=2"))
                    .anyMatch(line -> line.contains("PROGRESS id=" + execution + " groups=1 files=2"))
                    .anyMatch(line -> line.contains("FINISHED id=" + execution + " state=CANCELLED groups=1 files=2"))
                    .noneMatch(line -> line.contains(token) || line.contains("fixture://"));
        } finally {
            release.countDown();
            jobs.close();
            logger.detachAppender(events);
            events.stop();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void statusAndFinishedLogDistinguishCleanupRecordsFromBlockedWorks(boolean partial) throws Exception {
        var migration = mock(WorkStorageMigration.class);
        int blockedWorks = partial ? 1 : 0;
        int blockedFiles = partial ? 3 : 0;
        String state = partial ? "PARTIAL" : "SUCCEEDED";
        var plan = new WorkStorageMigration.Plan("file:/", 2 + blockedWorks, 2 + blockedFiles, 1, java.util.List.of());
        when(migration.preview()).thenReturn(plan);
        when(migration.preview(any())).thenReturn(plan);
        when(migration.migrate(anyString(), any(), any())).thenReturn(
                new WorkStorageMigration.Result(2, 2, 1, blockedWorks, blockedFiles, java.util.Map.of("STORAGE_PATH_OCCUPIED", 1L)));
        var jobs = new StorageMigrationJobs(migration, (namespace, locale, key) -> java.util.Optional.empty());
        var mvc = MockMvcBuilders.standaloneSetup(new StorageMigrationController(jobs, TestI18nBeans.appMessages())).build();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(StorageMigrationJobs.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var start = mvc.perform(post(ROOT).param("token", jobs.preview().token().toString()))
                    .andExpect(status().isAccepted()).andReturn();
            String location = start.getResponse().getHeader("Location");
            assertNotNull(location);
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                while (jobs.current().orElseThrow().active()) Thread.sleep(5);
            });
            jobs.close();
            mvc.perform(get(location)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value(state))
                    .andExpect(jsonPath("$.works").value(2)).andExpect(jsonPath("$.files").value(2))
                    .andExpect(jsonPath("$.pendingCleanup").value(1))
                    .andExpect(jsonPath("$.blockedWorks").value(blockedWorks))
                    .andExpect(jsonPath("$.blockedFiles").value(blockedFiles))
                    .andExpect(jsonPath("$.cleanupReasons.STORAGE_PATH_OCCUPIED").value(1));
            String execution = location.substring(location.lastIndexOf('/') + 1);
            org.assertj.core.api.Assertions.assertThat(events.list)
                    .filteredOn(event -> event.getFormattedMessage().contains("WORK_STORAGE_MIGRATION_FINISHED id=" + execution))
                    .singleElement().satisfies(event -> {
                        assertEquals(partial ? ch.qos.logback.classic.Level.WARN : ch.qos.logback.classic.Level.INFO, event.getLevel());
                        org.assertj.core.api.Assertions.assertThat(event.getFormattedMessage()).contains(
                                "state=" + state + " groups=2 files=2", "pendingCleanup=1",
                                "blockedGroups=" + blockedWorks + " blockedFiles=" + blockedFiles,
                                "cleanupReasons={STORAGE_PATH_OCCUPIED=1}");
                    });
        } finally {
            jobs.close();
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test void changedInventoryInvalidatesTokenAndProviderDetailsStayPrivate() throws Exception {
        var migration = mock(WorkStorageMigration.class);
        var local = java.util.List.of(new WorkStorageMigration.Source("file:/", 3));
        when(migration.preview()).thenReturn(new WorkStorageMigration.Plan("x:/", 1, 2, 0, local),
                new WorkStorageMigration.Plan("x:/", 2, 3, 0, local)).thenThrow(new IOException("fixture-secret"));
        // 数量不变，但文件已换到别处：确认的预览同样失效。
        when(migration.preview(any())).thenReturn(new WorkStorageMigration.Plan("x:/", 2, 3, 0,
                java.util.List.of(new WorkStorageMigration.Source("x:/old", 3))));
        var jobs = new StorageMigrationJobs(migration, (namespace, locale, key) -> java.util.Optional.empty());
        var mvc = MockMvcBuilders.standaloneSetup(new StorageMigrationController(jobs, TestI18nBeans.appMessages())).build();
        UUID before = jobs.preview().token();
        UUID updated = jobs.preview().token();
        assertNotEquals(before, updated);
        mvc.perform(post(ROOT).param("token", before.toString())).andExpect(status().isConflict());
        mvc.perform(post(ROOT).param("token", updated.toString())).andExpect(status().isAccepted());
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
            while (jobs.current().orElseThrow().active()) Thread.sleep(5);
        });
        mvc.perform(get(ROOT)).andExpect(jsonPath("$.state").value("FAILED"))
                .andExpect(jsonPath("$.error").value("STORAGE_TARGET_CHANGED"));
        verify(migration, never()).migrate(anyString(), any(), any());
        mvc.perform(post("/api/settings/storage/migration-previews")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("STORAGE_MIGRATION_FAILED"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("fixture-secret"))));
        jobs.close();
    }
}
