package top.sywyar.pixivdownload.schedule.batch;

import jakarta.servlet.AsyncEvent;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.sywyar.pixivdownload.config.AsyncConfig;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PacketProgressTimeoutTest {
    @Test void batchTimeoutEndsStreamAndLastEventIdReplaysTheNextChange() throws Exception {
        var progress = new PacketProgress();
        var service = mock(ManualBatchService.class);
        when(service.events(nullable(String.class), isNull())).thenAnswer(call -> progress.stream(call.getArgument(0), null));
        var mvc = MockMvcBuilders.standaloneSetup(new ManualBatchController(service, null, TestI18nBeans.appMessages())).build();
        String path = "/api/download/batches/events";
        try {
            var first = mvc.perform(get(path)).andReturn();
            await().until(() -> first.getResponse().isCommitted());
            String cursor = first.getResponse().getContentAsString().lines()
                    .filter(line -> line.startsWith("id:")).findFirst().orElseThrow().substring(3).trim();
            expire(first);
            assertThat(first.getAsyncResult(1000)).isNull();
            mvc.perform(asyncDispatch(first)).andExpect(status().isOk());

            progress.changed(UUID.randomUUID(), null, null, "FINISHED");
            var next = mvc.perform(get(path).header("Last-Event-ID", cursor)).andReturn();
            await().until(() -> next.getResponse().isCommitted());
            assertThat(next.getResponse().getContentAsString()).contains("event:change", "FINISHED").doesNotContain("event:reset");
            expire(next);
            assertThat(next.getAsyncResult(1000)).isNull();
            mvc.perform(asyncDispatch(next)).andExpect(status().isOk());
        } finally {
            progress.stop();
        }
    }

    @Test void mvcClosesCommittedEventStreamsAndPropagatesOtherTimeouts() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Mvc.class, Streams.class);
            context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("asyncConfig", new AsyncConfig()));
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var stream = mvc.perform(get("/stream")).andReturn();
            assertThat(stream.getResponse().isCommitted()).isTrue();
            expire(stream);
            assertThat(stream.getAsyncResult(1000)).isNull();
            mvc.perform(asyncDispatch(stream)).andExpect(status().isOk());
            assertThat(stream.getResponse().getContentAsString()).isEqualTo("data:ready\n\n");

            var pending = mvc.perform(get("/pending").header("Accept", "text/event-stream")).andReturn();
            expire(pending);
            assertThat(pending.getAsyncResult(1000)).isInstanceOf(AsyncRequestTimeoutException.class);
            mvc.perform(asyncDispatch(pending)).andExpect(status().isServiceUnavailable());
        }
    }

    private static void expire(MvcResult result) throws Exception {
        var async = (MockAsyncContext) result.getRequest().getAsyncContext();
        for (var listener : async.getListeners()) listener.onTimeout(new AsyncEvent(async));
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    static class Mvc {}

    @TestComponent
    @RestController
    static class Streams {
        @GetMapping("/stream") SseEmitter stream() throws Exception {
            var emitter = new SseEmitter();
            emitter.send("ready");
            return emitter;
        }

        @GetMapping("/pending") DeferredResult<String> pending() { return new DeferredResult<>(); }
    }
}
