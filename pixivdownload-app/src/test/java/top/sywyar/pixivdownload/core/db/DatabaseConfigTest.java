package top.sywyar.pixivdownload.core.db;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.i18n.AppMessages;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("SQLite 数据源配置")
class DatabaseConfigTest {

    @TempDir
    Path tempDir;

    private String previousDataDir;

    @BeforeEach
    void isolateDataDirectory() {
        previousDataDir = System.getProperty(RuntimeFiles.DATA_DIR_PROPERTY);
        System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, tempDir.resolve("data").toString());
    }

    @AfterEach
    void restoreDataDirectory() {
        if (previousDataDir == null) {
            System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
        } else {
            System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, previousDataDir);
        }
    }

    @Test
    @DisplayName("连接池容量只读取宿主数据库设置而不随下载业务并发推导")
    void poolCapacityComesFromDatabaseProperties() throws Exception {
        DatabasePoolProperties poolProperties = new DatabasePoolProperties();
        poolProperties.setMaximumPoolSize(34);

        var target = org.mockito.Mockito.spy(DatabaseProviderTestFixtures.resolve(poolProperties, tempDir.resolve("downloads").toString()));
        var pool = mock(HikariDataSource.class);
        org.mockito.Mockito.doReturn(pool).when(target).openPool(org.mockito.ArgumentMatchers.anyInt());
        try (var source = (top.sywyar.pixivdownload.core.db.provider.ProviderDataSource) new DatabaseConfig(
                poolProperties, mock(AppMessages.class)).dataSource(target, DatabaseProviderTestFixtures.registry(target), DatabaseProviderTestFixtures.session())) {
            org.mockito.Mockito.verify(target).openPool(34);
        }
        org.mockito.Mockito.verify(pool).close();
    }

    @Test
    @DisplayName("默认池的每条连接均使用 WAL 和等待超时，重开后仍读写原主库")
    void defaultConnectionsKeepSettingsAndExistingDatabase() throws Exception {
        Path database = tempDir.resolve("data/pixiv_download.db");
        Path downloads = tempDir.resolve("downloads");
        Files.createDirectories(database.getParent());
        Files.createDirectories(downloads);
        seed(database, "managed");
        seed(downloads.resolve("pixiv_download.db"), "legacy");
        DatabaseConfig config = new DatabaseConfig(new DatabasePoolProperties(), mock(AppMessages.class));

        var target = top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.resolve(new DatabasePoolProperties(), downloads.toString());
        try (var pool = (top.sywyar.pixivdownload.core.db.provider.ProviderDataSource) config.dataSource(target, DatabaseProviderTestFixtures.registry(target), DatabaseProviderTestFixtures.session());
             Connection first = pool.getConnection();
             Connection second = pool.getConnection();
             Connection third = pool.getConnection()) {
            for (Connection connection : java.util.List.of(first, second, third)) {
                assertThat(query(connection, "PRAGMA journal_mode")).isEqualTo("wal");
                assertThat(query(connection, "PRAGMA busy_timeout")).isEqualTo("5000");
                assertThat(query(connection, "SELECT value FROM original_data")).isEqualTo("managed");
            }
            try (var statement = first.createStatement()) {
                statement.executeUpdate("UPDATE original_data SET value = 'updated'");
            }
        }
        try (var pool = (top.sywyar.pixivdownload.core.db.provider.ProviderDataSource) config.dataSource(target, DatabaseProviderTestFixtures.registry(target), DatabaseProviderTestFixtures.session());
             Connection connection = pool.getConnection()) {
            assertThat(query(connection, "SELECT value FROM original_data")).isEqualTo("updated");
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + downloads.resolve("pixiv_download.db"))) {
            assertThat(query(connection, "SELECT value FROM original_data")).isEqualTo("legacy");
        }
        assertThat(target.localFile()).contains(database);
    }

    @Test
    @DisplayName("旧下载根数据库迁入 data 后保持原记录且后续启动复用迁入库")
    void migratesLegacyDatabaseWithoutStartingEmpty() throws Exception {
        Path downloads = Files.createDirectories(tempDir.resolve("downloads"));
        Path legacy = downloads.resolve("pixiv_download.db");
        seed(legacy, "retained");
        DatabaseConfig config = new DatabaseConfig(new DatabasePoolProperties(), mock(AppMessages.class));
        var target = top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.resolve(new DatabasePoolProperties(), downloads.toString());
        for (int restart = 0; restart < 2; restart++) {
            try (var pool = (top.sywyar.pixivdownload.core.db.provider.ProviderDataSource) config.dataSource(target, DatabaseProviderTestFixtures.registry(target), DatabaseProviderTestFixtures.session());
                 Connection connection = pool.getConnection()) {
                assertThat(query(connection, "SELECT value FROM original_data")).isEqualTo("retained");
            }
        }
        assertThat(tempDir.resolve("data/pixiv_download.db")).isRegularFile();
        assertThat(legacy).doesNotExist();
    }

    @Test
    void exhaustedWriteAdmissionReleasesConnectionAndLeavesCallbackUntouched() throws Exception {
        var config = new DatabaseConfig(new DatabasePoolProperties(), mock(AppMessages.class));
        var target = DatabaseProviderTestFixtures.sqlite(tempDir.resolve("data/busy.db"));
        try (var source = (top.sywyar.pixivdownload.core.db.provider.ProviderDataSource)
                config.dataSource(target, DatabaseProviderTestFixtures.registry(target), DatabaseProviderTestFixtures.session());
             var blocker = source.getConnection(); var statement = blocker.createStatement()) {
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE records (id INTEGER PRIMARY KEY)");
            var manager = config.transactionManager(source, target);
            var journal = top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.journal(source, manager);
            var publisher = new top.sywyar.pixivdownload.core.asset.StagedFileDeletion(
                    top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages(), journal);
            Path staged = Files.writeString(tempDir.resolve("new"), "replacement");
            Path output = Files.writeString(tempDir.resolve("published"), "original");
            Runnable record = () -> jdbc.update("INSERT INTO records VALUES (1)");
            statement.execute("BEGIN IMMEDIATE");
            long started = System.nanoTime();
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    publisher.changeFiles(java.util.Map.of(output, staged), java.util.List.of(), record))
                    .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseBusyException.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isBetween(4_500L, 7_500L);
            assertThat(Files.readString(output)).isEqualTo("original");
            assertThat(journal.operations()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM records", Integer.class)).isZero();
            statement.execute("ROLLBACK");
            publisher.changeFiles(java.util.Map.of(output, staged), java.util.List.of(), record);
            assertThat(Files.readString(output)).isEqualTo("replacement");
            assertThat(journal.operations()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM records", Integer.class)).isOne();
            assertThat(jdbc.queryForObject("PRAGMA busy_timeout", Integer.class)).isEqualTo(5000);
        }
    }

    @Test
    void waitingWriterCanBeInterruptedBeforeBorrowingAndDoesNotBlockReaders() throws Exception {
        var config = new DatabaseConfig(new DatabasePoolProperties(), mock(AppMessages.class));
        Path file = tempDir.resolve("data/interrupt.db");
        var target = DatabaseProviderTestFixtures.sqlite(file);
        var lock = (java.util.concurrent.locks.ReentrantLock) target.writeStartLock().orElseThrow();
        assertThat(DatabaseProviderTestFixtures.sqlite(file).writeStartLock().orElseThrow()).isSameAs(lock);
        assertThat(DatabaseProviderTestFixtures.sqlite(tempDir.resolve("other.db")).writeStartLock().orElseThrow()).isNotSameAs(lock);
        try (var source = target.openPool(1)) {
            var manager = config.transactionManager(source, target);
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var writer = Thread.ofPlatform().unstarted(() -> {
                try {
                    new TransactionTemplate(manager).executeWithoutResult(status -> { throw new AssertionError("unexpected write"); });
                } catch (Throwable caught) {
                    failure.set(caught);
                }
            });
            lock.lock();
            try {
                writer.start();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!lock.hasQueuedThread(writer) && System.nanoTime() < until) Thread.sleep(5);
                assertThat(lock.hasQueuedThread(writer)).isTrue();
                var read = new TransactionTemplate(manager);
                read.setReadOnly(true);
                Integer value = read.execute(status -> new JdbcTemplate(source).queryForObject("SELECT 1", Integer.class));
                assertThat(value).isOne();
                writer.interrupt();
                writer.join(2000);
                assertThat(failure.get()).isInstanceOf(java.util.concurrent.CancellationException.class);
            } finally {
                lock.unlock();
                writer.interrupt();
                writer.join(2000);
            }
        }
    }

    private static void seed(Path database, String value) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE original_data (value TEXT)");
            try (var insert = connection.prepareStatement("INSERT INTO original_data VALUES (?)")) {
                insert.setString(1, value);
                insert.executeUpdate();
            }
        }
    }

    private static String query(Connection connection, String sql) throws Exception {
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            assertThat(result.next()).isTrue();
            return result.getString(1);
        }
    }
    @Test
    @DisplayName("读后写事务等待写者且不阻塞普通查询，两次写入均成功提交")
    void readThenWriteTransactionsWaitWithoutBlockingQueries() throws Exception {
        var workers = Executors.newSingleThreadExecutor();
        var config = new DatabaseConfig(new DatabasePoolProperties(), mock(AppMessages.class));
        var target = top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.sqlite(tempDir.resolve("data/transactions.db"));
        try (var source = (top.sywyar.pixivdownload.core.db.provider.ProviderDataSource)
                config.dataSource(target, DatabaseProviderTestFixtures.registry(target), DatabaseProviderTestFixtures.session())) {
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE records (id INTEGER PRIMARY KEY, value TEXT)");
            var manager = config.transactionManager(source, target);
            var first = new TransactionTemplate(manager);
            Future<?> second = first.execute(status -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM records", Integer.class)).isZero();
                var attempting = new CountDownLatch(1);
                var writer = workers.submit(() -> {
                    attempting.countDown();
                    new TransactionTemplate(manager).executeWithoutResult(inner -> {
                        jdbc.queryForObject("SELECT COUNT(*) FROM records", Integer.class);
                        jdbc.update("INSERT INTO records VALUES (2, 'second')");
                    });
                });
                try {
                    assertThat(attempting.await(5, TimeUnit.SECONDS)).isTrue();
                    writer.get(250, TimeUnit.MILLISECONDS);
                } catch (TimeoutException waitingForWriter) {
                    // 写者等待不能阻塞普通查询或显式只读事务。
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                try (var reader = source.getConnection(); var read = reader.createStatement();
                     var rows = read.executeQuery("SELECT COUNT(*) FROM records")) {
                    assertThat(rows.next()).isTrue();
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                jdbc.update("INSERT INTO records VALUES (1, 'first')");
                var reader = new TransactionTemplate(manager);
                reader.setReadOnly(true);
                reader.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                Integer visible = reader.execute(ignored -> jdbc.queryForObject("SELECT COUNT(*) FROM records", Integer.class));
                assertThat(visible).isZero();
                return writer;
            });
            second.get(5, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM records", Integer.class)).isEqualTo(2);
            first.executeWithoutResult(status -> {
                jdbc.update("DELETE FROM records");
                status.setRollbackOnly();
            });
            jdbc.update("INSERT INTO records VALUES (3, 'after rollback')");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM records", Integer.class)).isEqualTo(3);
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
