package com.fss.backend.notification;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the client against a local stand-in for the Telegram Bot API. */
class TelegramClientTest {
    private static final String TOKEN = "123456:secret-TOKEN_value";
    private static final String OK = "{\"ok\":true,\"result\":{}}";

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<JsonNode> bodies = new CopyOnWriteArrayList<>();
    private final Deque<Object[]> answers = new ArrayDeque<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private HttpServer server;
    private TelegramClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            bodies.add(json.readTree(exchange.getRequestBody().readAllBytes()));
            Object[] answer;
            synchronized (answers) {
                answer = answers.isEmpty() ? new Object[]{200, OK} : answers.removeFirst();
            }
            byte[] bytes = ((String) answer[1]).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders((int) answer[0], bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        client = new TelegramClient(json, "http://127.0.0.1:" + server.getAddress().getPort(), TOKEN, "-42", Duration.ofMillis(10));
        logs.start();
        ((Logger) LoggerFactory.getLogger(TelegramClient.class)).addAppender(logs);
    }

    @AfterEach
    void stop() {
        ((Logger) LoggerFactory.getLogger(TelegramClient.class)).detachAppender(logs);
        server.stop(0);
        for (ILoggingEvent event : logs.list) {
            assertFalse(event.getFormattedMessage().contains(TOKEN), "token leaked into the log: " + event.getFormattedMessage());
        }
    }

    @Test
    void sendsTheTextToTheChat() {
        assertTrue(client.send("Đơn hàng mới ₫"));

        assertEquals(List.of("/bot" + TOKEN + "/sendMessage"), paths);
        assertEquals("-42", bodies.get(0).get("chat_id").asText());
        assertEquals("Đơn hàng mới ₫", bodies.get(0).get("text").asText());
        assertTrue(logs.list.isEmpty());
    }

    @Test
    void waitsAndRetriesWhenTelegramSaysTooManyRequests() {
        answer(429, "{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests: retry after 1\",\"parameters\":{\"retry_after\":1}}");
        long startedAt = System.nanoTime();

        assertTrue(client.send("a"));

        assertEquals(2, paths.size());
        assertTrue(Duration.ofNanos(System.nanoTime() - startedAt).toMillis() >= 900);
    }

    @Test
    void followsTheGroupToItsNewIdAfterASupergroupUpgrade() {
        answer(400, "{\"ok\":false,\"error_code\":400,\"description\":\"Bad Request: group chat was upgraded to a supergroup chat\","
                + "\"parameters\":{\"migrate_to_chat_id\":-1001234567890}}");

        assertTrue(client.send("a"));
        assertTrue(client.send("b"));

        assertEquals(List.of("-42", "-1001234567890", "-1001234567890"), bodies.stream().map(b -> b.get("chat_id").asText()).toList());
        assertTrue(logs.list.get(0).getFormattedMessage().contains("TELEGRAM_CHAT_ID=-1001234567890"));
    }

    @Test
    void doesNotRetryWhenTheBotWasRemovedOrTheTokenIsWrong() {
        answer(403, "{\"ok\":false,\"error_code\":403,\"description\":\"Forbidden: bot was kicked from the group chat\"}");

        assertFalse(client.send("a"));

        assertEquals(1, paths.size());
        assertEquals("Telegram notification not delivered: 403 Forbidden: bot was kicked from the group chat",
                logs.list.get(0).getFormattedMessage());
    }

    @Test
    void givesUpAfterThreeFailedAttempts() {
        for (int i = 0; i < 3; i++) answer(502, "<html>Bad Gateway " + TOKEN + "</html>");

        assertFalse(client.send("a"));
        assertEquals(3, paths.size());
        assertTrue(client.send("b"), "the next message is tried again");
    }

    @Test
    void anUnreachableServerIsReportedWithoutTheUrl() {
        server.stop(0);

        assertFalse(client.send("a"));

        assertEquals(1, logs.list.size());
        assertTrue(logs.list.get(0).getFormattedMessage().startsWith("Telegram notification not delivered: "));
    }

    private void answer(int status, String body) {
        synchronized (answers) {
            answers.add(new Object[]{status, body});
        }
    }
}
