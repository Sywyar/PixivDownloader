package top.sywyar.pixivdownload.config.credential;

import java.io.IOException;

/** 操作系统按当前用户保管的保护密钥；条目以安装实例的非秘密标识区分。 */
interface SystemSecretStore {
    /** 无需用户交互即可写入时返回 null，否则返回不含敏感信息的英文原因。 */
    String unavailableReason();

    /** 条目不存在时返回 null；存储被锁定或拒绝访问时抛出异常，不能当作不存在。 */
    byte[] find(String id) throws IOException;

    void save(String id, byte[] secret) throws IOException;
}
