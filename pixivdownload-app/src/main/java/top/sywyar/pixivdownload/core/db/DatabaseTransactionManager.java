package top.sywyar.pixivdownload.core.db;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import top.sywyar.pixivdownload.core.database.DatabaseBusyException;
import top.sywyar.pixivdownload.core.database.DatabaseUnavailableException;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

@Slf4j
final class DatabaseTransactionManager extends JdbcTransactionManager {
    private static final int WRITE_WAIT_MS = 5_000;
    private static final int ATTEMPT_MS = 250;
    private static final int SLOW_MS = 1_000;
    private final DatabaseTarget target;
    private final ScopedValue<Long> deadline = ScopedValue.newInstance();
    private final ConcurrentHashMap<Object, WriteTiming> activeWrites = new ConcurrentHashMap<>();

    private record WriteTiming(String name, long acquired, long waitMs) {}

    DatabaseTransactionManager(DataSource source, DatabaseTarget target) {
        super(source);
        this.target = target;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        if (UnavailableDataSource.isUnavailable(obtainDataSource())) throw new DatabaseUnavailableException();
        if (definition.isReadOnly()) {
            super.doBegin(transaction, definition);
            return;
        }

        long start = System.nanoTime();
        long end = start + TimeUnit.MILLISECONDS.toNanos(WRITE_WAIT_MS);
        Lock lock;
        try {
            lock = target.writeStartLock().orElse(null);
        } catch (SQLException failure) {
            throw new CannotCreateTransactionException("Could not resolve database transaction target", failure);
        }
        if (lock != null) {
            try {
                if (!lock.tryLock(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    throw busy(definition, start, 0);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException("Interrupted during database write admission");
            }
        }
        try {
            beginWrite(transaction, definition, start, end);
        } finally {
            if (lock != null) lock.unlock();
        }
    }

    private void beginWrite(Object transaction, TransactionDefinition definition, long start, long end) {
        boolean canReborrow = !TransactionSynchronizationManager.hasResource(obtainDataSource());
        int attempts = 0;
        do {
            attempts++;
            long attemptStart = System.nanoTime();
            try {
                ScopedValue.where(deadline, end).run(() -> super.doBegin(transaction, definition));
                long acquired = System.nanoTime();
                activeWrites.put(transaction, new WriteTiming(definition.getName(), acquired,
                        TimeUnit.NANOSECONDS.toMillis(acquired - start)));
                return;
            } catch (CannotCreateTransactionException failure) {
                // Spring releases a newly borrowed connection before returning the begin failure.
                if (failure.getCause() instanceof CancellationException cancelled) throw cancelled;
                if (!(failure.getCause() instanceof DatabaseBusyException)) throw failure;
            }
            checkInterrupted();
            // A provider can report contention immediately. Release the lease before waiting out the slice.
            if (canReborrow) {
                long now = System.nanoTime();
                long delay = Math.min(end - now, TimeUnit.MILLISECONDS.toNanos(ATTEMPT_MS) - (now - attemptStart));
                try {
                    TimeUnit.NANOSECONDS.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("Interrupted during database write admission");
                }
            }
        } while (canReborrow && System.nanoTime() - end < 0);
        throw busy(definition, start, attempts);
    }

    private DatabaseBusyException busy(TransactionDefinition definition, long start, int attempts) {
        log.warn("Database write admission failed: operation={} attemptId={} attempts={} waitMs={}",
                definition.getName(), attemptId(), attempts,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        return new DatabaseBusyException();
    }

    @Override
    protected void prepareTransactionalConnection(Connection connection, TransactionDefinition definition) throws SQLException {
        super.prepareTransactionalConnection(connection, definition);
        if (definition.isReadOnly()) {
            target.prepareTransaction(connection, true);
            return;
        }
        checkInterrupted();
        long remaining = deadline.get() - System.nanoTime();
        try {
            int waitMs = Math.clamp(TimeUnit.NANOSECONDS.toMillis(remaining), 0, ATTEMPT_MS);
            target.prepareTransaction(connection, false, waitMs);
            checkInterrupted();
        } catch (SQLTimeoutException failure) {
            if (!"55P03".equals(failure.getSQLState())) throw failure;
            throw new DatabaseBusyException();
        }
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
        try {
            super.doCommit(status);
        } finally {
            logCompletedWrite(status.getTransaction());
        }
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
        try {
            super.doRollback(status);
        } finally {
            logCompletedWrite(status.getTransaction());
        }
    }

    private void logCompletedWrite(Object transaction) {
        var timing = activeWrites.remove(transaction);
        if (timing == null) return;
        long heldMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timing.acquired());
        if (heldMs >= SLOW_MS || timing.waitMs() >= SLOW_MS) {
            log.warn("Slow database write: operation={} attemptId={} waitMs={} holdMs={}",
                    timing.name(), attemptId(), timing.waitMs(), heldMs);
        }
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
        activeWrites.remove(transaction);
        super.doCleanupAfterCompletion(transaction);
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("Interrupted during database write admission");
    }

    private static UUID attemptId() {
        return DownloadAttempt.CURRENT_ID.isBound() ? DownloadAttempt.CURRENT_ID.get() : null;
    }
}
