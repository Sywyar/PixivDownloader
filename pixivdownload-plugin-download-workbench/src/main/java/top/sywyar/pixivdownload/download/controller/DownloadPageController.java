package top.sywyar.pixivdownload.download.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
public final class DownloadPageController {
    @GetMapping("/pixiv-batch.html")
    public ResponseEntity<Void> page(HttpServletRequest request) {
        String target = request.getContextPath() + "/pixiv-batch-alt.html";
        String query = request.getQueryString();
        return ResponseEntity.status(HttpStatus.FOUND)
                .cacheControl(CacheControl.noStore())
                .location(URI.create(query == null ? target : target + "?" + query))
                .build();
    }
}
