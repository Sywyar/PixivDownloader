package top.sywyar.pixivdownload.plugin.web.remote;

import top.sywyar.pixivdownload.plugin.api.contract.remote.RemoteOperation;
import top.sywyar.pixivdownload.plugin.api.contract.remote.RemoteService;
import top.sywyar.pixivdownload.plugin.api.contract.schema.ValueProperty;
import top.sywyar.pixivdownload.plugin.api.contract.schema.ValueSchema;
import top.sywyar.pixivdownload.plugin.api.web.AccessPolicy;
import top.sywyar.pixivdownload.plugin.api.web.HttpMethod;

/** 独立测试契约。变更时用 SDK 的 SchemaGenerator 重建对应的 .remote.json。 */
@RemoteService(owner = "remote-test-contract")
public interface RemoteLeaseContract {
    @RemoteOperation(path = "/api/remote-test", method = HttpMethod.POST, access = AccessPolicy.ADMIN)
    Value execute(Value value);

    default Value execute(String localOnly) { throw new AssertionError("内部重载不得经远程分派"); }
    default Value localOnly(Value value) { throw new AssertionError("未声明方法不得经远程分派"); }

    @ValueSchema
    record Value(@ValueProperty(required = true, nullable = false) String text) {}
}
