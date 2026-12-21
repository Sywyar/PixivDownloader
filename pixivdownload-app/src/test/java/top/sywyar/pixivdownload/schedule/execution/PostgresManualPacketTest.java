package top.sywyar.pixivdownload.schedule.execution;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import top.sywyar.pixivdownload.core.db.PostgresTestDatabase;

@EnabledIfEnvironmentVariable(named = "PIXIV_TEST_POSTGRES_URL", matches = ".+")
class PostgresManualPacketTest extends ManualBatchServiceTest {
    private PostgresTestDatabase database;

    @BeforeEach void openDatabase() throws Exception { database = new PostgresTestDatabase(); }

    @Override javax.sql.DataSource dataSource() { return database.pool(); }

    @AfterEach void closeDatabase() throws Exception { if (database != null) database.close(); }

    @Test
    void queueGroupsAndCapacityWithSmallGroup() throws Exception {
        exerciseQueueGroups(6);
    }
}
