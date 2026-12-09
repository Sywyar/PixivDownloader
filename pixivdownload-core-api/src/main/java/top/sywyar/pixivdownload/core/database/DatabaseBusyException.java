package top.sywyar.pixivdownload.core.database;

/** 写事务在锁等待期内未能启动。 */
public final class DatabaseBusyException extends RuntimeException {
    /** 可重试的事务启动失败错误码。 */
    public static final String CODE = "DATABASE_BUSY";

    /** 创建隐藏驱动细节的异常。 */
    public DatabaseBusyException() {
        super(CODE);
    }
}
