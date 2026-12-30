package top.sywyar.pixivdownload.core.db;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("PostgreSQL 测试夹具的资源释放")
class PostgresTestDatabaseTest {
    @Test
    @org.junit.jupiter.api.Tag("postgres")
    @EnabledIfEnvironmentVariable(named = "PIXIV_TEST_POSTGRES_URL", matches = ".+")
    @DisplayName("连接池关闭失败后仍删除本次 schema 并释放管理连接")
    void closesAdminWhenPoolCloseFails() throws Exception {
        var failure = new IllegalStateException("pool close failure");
        var pool = mock(HikariDataSource.class);
        doThrow(failure).when(pool).close();
        var target = mock(DatabaseTarget.class);
        when(target.openPool(anyInt())).thenReturn(pool);
        var url = System.getenv("PIXIV_TEST_POSTGRES_URL");
        var user = System.getenv("PIXIV_TEST_POSTGRES_USER");
        var password = System.getenv("PIXIV_TEST_POSTGRES_PASSWORD");
        try (var admin = DriverManager.getConnection(url, user, password)) {
            PostgresTestDatabase database;
            try (var driver = mockStatic(DriverManager.class);
                 var fixtures = mockStatic(DatabaseProviderTestFixtures.class)) {
                driver.when(() -> DriverManager.getConnection(url, user, password)).thenReturn(admin);
                fixtures.when(() -> DatabaseProviderTestFixtures.resolve(any(), anyString())).thenReturn(target);
                database = new PostgresTestDatabase();
            }
            try (var check = DriverManager.getConnection(database.properties().getJdbcUrl(), user, password)) {
                assertThat(check.getSchema()).isNotBlank();
                assertThatThrownBy(database::close).isSameAs(failure);
                assertThat(admin.isClosed()).isTrue();
                assertThat(check.getSchema()).isNull();
            }
        }
    }

    private enum FailurePoint { STATEMENT, CREATE_SCHEMA, CLOSE_STATEMENT }

    @ParameterizedTest
    @EnumSource(FailurePoint.class)
    @DisplayName("建 schema 失败时释放管理连接，已建成的 schema 仍清理")
    void closesAdminOnSchemaFailure(FailurePoint point) throws Exception {
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        var cleanup = mock(Statement.class);
        var failure = new SQLException("fixture schema failure");
        when(connection.createStatement()).thenReturn(statement, cleanup);
        switch (point) {
            case STATEMENT -> when(connection.createStatement()).thenThrow(failure);
            case CREATE_SCHEMA -> when(statement.execute(anyString())).thenThrow(failure);
            case CLOSE_STATEMENT -> doThrow(failure).when(statement).close();
        }
        try (var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(nullable(String.class), nullable(String.class), nullable(String.class)))
                    .thenReturn(connection);
            assertThatThrownBy(PostgresTestDatabase::new).isSameAs(failure);
        }
        verify(connection).close();
        if (point == FailurePoint.CLOSE_STATEMENT) verify(cleanup).execute(startsWith("DROP SCHEMA test_"));
        else verifyNoInteractions(cleanup);
    }

    @Test
    @DisplayName("初始化致命错误继续传播并释放已取得的管理连接")
    void closesAdminOnFatalFailure() throws Exception {
        var connection = mock(Connection.class);
        var failure = new LinkageError("fixture initialization failure");
        when(connection.createStatement()).thenThrow(failure);
        try (var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(nullable(String.class), nullable(String.class), nullable(String.class)))
                    .thenReturn(connection);
            assertThatThrownBy(PostgresTestDatabase::new).isSameAs(failure);
        }
        verify(connection).close();
    }

    @Test
    @DisplayName("普通关闭失败保留为初始化错误的附加诊断")
    void retainsCleanupFailure() throws Exception {
        var connection = mock(Connection.class);
        var failure = new SQLException("fixture initialization failure");
        var cleanup = new SQLException("fixture cleanup failure");
        when(connection.createStatement()).thenThrow(failure);
        doThrow(cleanup).when(connection).close();
        try (var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(nullable(String.class), nullable(String.class), nullable(String.class)))
                    .thenReturn(connection);
            assertThatThrownBy(PostgresTestDatabase::new).isSameAs(failure).hasSuppressedException(cleanup);
        }
    }

    @Test
    @DisplayName("关闭时的 JVM 致命错误优先传播并保留初始化错误")
    void propagatesFatalCleanup() throws Exception {
        var connection = mock(Connection.class);
        var failure = new SQLException("fixture initialization failure");
        var cleanup = new VirtualMachineError("fixture cleanup failure") {};
        when(connection.createStatement()).thenThrow(failure);
        doThrow(cleanup).when(connection).close();
        try (var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(nullable(String.class), nullable(String.class), nullable(String.class)))
                    .thenReturn(connection);
            assertThatThrownBy(PostgresTestDatabase::new).isSameAs(cleanup).hasSuppressedException(failure);
        }
    }
}
