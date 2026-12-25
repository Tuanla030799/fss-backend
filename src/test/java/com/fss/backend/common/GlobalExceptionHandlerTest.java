package com.fss.backend.common;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.catalina.connector.ClientAbortException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {
    @RestController
    static class Failing {
        @GetMapping("/fail/{kind}")
        String fail(@PathVariable String kind) throws IOException {
            switch (kind) {
                case "stream-closed" -> throw new AsyncRequestNotUsableException("ServletOutputStream failed to flush: Broken pipe");
                case "client-abort" -> throw new ClientAbortException(new IOException("Connection reset by peer"));
                default -> throw new IllegalStateException("bug");
            }
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Failing()).setControllerAdvice(new GlobalExceptionHandler()).build();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        logs.start();
        ((Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class)).addAppender(logs);
    }

    @AfterEach
    void release() {
        ((Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class)).detachAppender(logs);
    }

    @Test
    void aClientThatWentAwayIsNotAnError() throws Exception {
        for (String kind : new String[]{"stream-closed", "client-abort"}) {
            mvc.perform(get("/fail/" + kind)).andExpect(content().string(""));
        }
        assertEquals(0, errors());
    }

    @Test
    void aBugIsLoggedAsAnErrorAndAnswered500() throws Exception {
        mvc.perform(get("/fail/bug")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        assertEquals(1, errors());
    }

    private long errors() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.ERROR).count();
    }
}
