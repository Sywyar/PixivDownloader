package top.sywyar.pixivdownload.multimodal.api;

import java.util.List;
import java.util.UUID;

/**
 * 可选的多模态推理能力：文本与图片输入，文本输出。
 * 提供者缺席时使用方得到空服务，不应伪造结果；提供者撤回后旧代理拒绝新调用，上传句柄随之失效。
 * 提供者的业务失败以 {@link Status} 返回。宿主服务代理的准入、复制与生命周期错误单独以服务访问异常报告。
 *
 * <p>兼容约定：同一主版本内，新增方法必须带返回 {@link Status#UNSUPPORTED} 的默认实现；record 新增字段时保留原构造器；
 * 使用方须把不认识的状态当作失败，不写没有 default 分支的状态 switch。删除、改名、改变类型或含义须提升主版本。
 */
public interface MultimodalInference {
    String CONTRACT_ID = "multimodal-inference-contract";
    /** 单次 {@link #append} 的字节上限；为跨插件复制预算预留空间。 */
    int CHUNK_BYTES = 512 * 1024;

    enum Role { SYSTEM, USER, ASSISTANT }

    /** 稳定结果码，供使用方区分处理方式；不得用展示文本判断原因。 */
    enum Status {
        OK,
        /** 当前提供者不支持所请求的能力，换用其它输入或提供者。 */
        UNSUPPORTED,
        /** 未启用或缺少必要配置，需要用户补全设置。 */
        NOT_CONFIGURED,
        /** 配置与请求携带的身份不一致，任务应暂停并由用户确认。 */
        CONFIG_CHANGED,
        /** 请求结构不合法，修正前重试没有意义。 */
        INVALID_REQUEST,
        /** 句柄不存在、已过期或尚未上传完整，需要重新上传。 */
        MEDIA_UNAVAILABLE,
        /** 超出 {@link Capabilities} 公布的限制，需要缩小输入。 */
        LIMIT_EXCEEDED,
        /** 提供者并发或暂存容量已满，可稍后重试。 */
        BUSY,
        /** 模型服务明确拒绝，例如鉴权失败、参数不支持或内容审核。 */
        REJECTED,
        /** 模型服务限流，可稍后重试。 */
        RATE_LIMITED,
        /** 传输失败、服务端错误或回复无法使用；请求可能已被计费。 */
        FAILED
    }

    /**
     * 当前能力与限制；只读取本地配置，不触网，也不证明所选模型真的支持图片。
     *
     * @param configured           是否已启用并填写地址与模型
     * @param fingerprint          当前结果相关配置的稳定身份，不含凭据；未配置时为空
     * @param mediaTypes           接受的图片类型
     * @param maxMediaPerRequest   单次请求的图片数上限
     * @param maxMediaBytes        单张图片的原始字节上限
     * @param maxRequestMediaBytes 单次请求全部图片的原始字节上限
     * @param maxTextChars         单次请求全部文本的 UTF-16 长度上限
     * @param maxMessages          单次请求的消息数上限
     * @param maxParts             单次请求全部消息的片段数上限，包括文本和图片
     * @param maxReplyChars        单次回复正文的 UTF-16 长度上限
     */
    record Capabilities(boolean configured, String fingerprint, List<String> mediaTypes,
                        int maxMediaPerRequest, int maxMediaBytes, int maxRequestMediaBytes,
                        int maxTextChars, int maxMessages, int maxParts, int maxReplyChars) {}

    /** 打开上传的结果；仅 {@link Status#OK} 时 media 非空。 */
    record Upload(Status status, UUID media) {}

    /** 文本与图片二选一；图片只允许出现在用户消息中。 */
    record Part(String text, UUID media) {}

    record Message(Role role, List<Part> parts) {}

    /**
     * 一次推理请求。
     *
     * @param callType            用途标识，只用于日志，限 64 个小写字母、数字、点、下划线或短横线
     * @param messages            非空消息序列，消息、片段和输入文本合计分别遵守 {@link Capabilities} 的上限
     * @param maxTokens           输出上限；为空时由服务端决定
     * @param jsonObject          要求 JSON 对象输出，提示词仍须自行说明结构
     * @param expectedFingerprint 持久任务保存的配置身份；为空表示使用当前配置
     */
    record Request(String callType, List<Message> messages, Integer maxTokens, boolean jsonObject,
                   String expectedFingerprint) {}

    /**
     * 一次推理的结果。
     *
     * @param status           稳定结果码
     * @param text             模型回复，仅成功时有非空且非纯空白正文
     * @param finishReason     模型报告的结束原因，可能为空
     * @param promptTokens     输入 token 数，可能为空
     * @param completionTokens 输出 token 数，可能为空
     * @param detail           提供者生成的安全摘要，可能为空；不得包含原始上游错误，不得持久化或据此判断原因
     */
    record Result(Status status, String text, String finishReason, Integer promptTokens,
                  Integer completionTokens, String detail) {}

    Capabilities capabilities();

    /** 登记一张图片并预留暂存空间；使用方必须在 finally 中关闭。闲置句柄会过期。 */
    Upload open(String mediaType, int length);

    /** 按顺序追加，offset 必须等于已写入长度，单片不超过 {@link #CHUNK_BYTES}。 */
    Status append(UUID media, int offset, byte[] bytes);

    /**
     * 同步推理；图片句柄在关闭前可复用。调用可能持续数分钟，不得在持锁或界面线程中执行。
     * 调用前应按 {@link #capabilities()} 检查消息、片段、文本和图片。通过宿主复制且超过提供者输入上限时，
     * 提供者在触网前返回 {@link Status#LIMIT_EXCEEDED}。宿主另有参数与结果共用的纯值复制预算。
     * 输入超出宿主预算时，代理在进入提供者前抛出 {@code ServiceAccessException(INVALID_VALUE)}。
     * 明确的内容过滤或拒绝返回 {@link Status#REJECTED}，其它缺少可用正文或超过回复上限的响应返回 {@link Status#FAILED}。
     */
    Result infer(Request request);

    /** 释放图片；允许重复关闭。 */
    void close(UUID media);
}
