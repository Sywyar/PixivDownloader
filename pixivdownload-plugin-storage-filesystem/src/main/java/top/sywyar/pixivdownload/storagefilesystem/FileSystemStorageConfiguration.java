package top.sywyar.pixivdownload.storagefilesystem;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.sywyar.pixivdownload.core.asset.FileTransactionService;

@Configuration(proxyBeanMethods = false)
public class FileSystemStorageConfiguration {
    @Bean public FileSystemStorage fileSystemStorage(FileTransactionService transactions) {
        return new FileSystemStorage(transactions);
    }
}
