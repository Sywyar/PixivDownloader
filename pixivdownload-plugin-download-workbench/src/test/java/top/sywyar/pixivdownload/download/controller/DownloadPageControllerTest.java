package top.sywyar.pixivdownload.download.controller;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DownloadPageControllerTest {
    @Test
    void bookmarkKeepsContextAndEncodedQuery() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new DownloadPageController()).build();
        mvc.perform(get(URI.create("/app/pixiv-batch.html?tab=schedule&q=%E7%94%BB%26")).contextPath("/app"))
                .andExpect(status().isFound())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(redirectedUrl("/app/pixiv-batch-alt.html?tab=schedule&q=%E7%94%BB%26"));
    }
}
