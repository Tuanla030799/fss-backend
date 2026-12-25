package com.fss.backend.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends text messages through the Telegram Bot API ({@code sendMessage}). The bot token is part of the request URL, so
 * nothing logged here may contain the URL: problems are logged as Telegram's own description, with the token redacted.
 */
final class TelegramClient {
    private static final Logger log = LoggerFactory.getLogger(TelegramClient.class);
    private static final int MAX_ATTEMPTS = 3;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final long MAX_RETRY_AFTER_SECONDS = 30;

    private record Attempt(boolean sent, boolean retry, Duration delay, String problem) {
        static final Attempt SENT = new Attempt(true, false, Duration.ZERO, null);

        static Attempt retry(Duration delay, String problem) {
            return new Attempt(false, true, delay, problem);
        }

        static Attempt failed(String problem) {
            return new Attempt(false, false, Duration.ZERO, problem);
        }
    }

    private final ObjectMapper json;
    private final HttpClient http;
    private final URI sendMessage;
    private final String token;
    private final Duration retryDelay;
    private volatile String chatId;

    /** @throws IllegalArgumentException when the token cannot be part of a URL (the message does not contain it) */
    TelegramClient(ObjectMapper json, String baseUrl, String token, String chatId, Duration retryDelay) {
        this.json = json;
        this.token = token;
        this.chatId = chatId;
        this.retryDelay = retryDelay;
        try {
            this.sendMessage = URI.create(baseUrl + "/bot" + token + "/sendMessage");
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("the bot token contains characters that are not allowed");
        }
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build();
    }

    /** Never throws. Transient failures (network, 429, 5xx) are retried; false means the message was dropped. */
    boolean send(String text) {
        String problem = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Attempt result = post(text);
            if (result.sent()) return true;
            problem = result.problem();
            if (!result.retry() || attempt == MAX_ATTEMPTS) break;
            try {
                Thread.sleep(result.delay().toMillis());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        log.warn("Telegram notification not delivered: {}", problem);
        return false;
    }

    private Attempt post(String text) {
        try {
            HttpRequest request = HttpRequest.newBuilder(sendMessage)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("chat_id", chatId, "text", text))))
                    .build();
            // HttpRequest.timeout() stops at the response headers; waiting on the future also bounds the body.
            HttpResponse<String> response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .get(REQUEST_TIMEOUT.plusSeconds(5).toMillis(), TimeUnit.MILLISECONDS);
            JsonNode answer = parse(response.body());
            if (response.statusCode() == 200 && answer.path("ok").asBoolean()) return Attempt.SENT;

            String problem = redact(response.statusCode() + " " + answer.path("description").asText("(no description)"));
            JsonNode parameters = answer.path("parameters");
            if (parameters.hasNonNull("migrate_to_chat_id")) {
                // Telegram gives a group a new id when it becomes a supergroup (e.g. after making the bot an admin).
                chatId = parameters.get("migrate_to_chat_id").asText();
                log.warn("The Telegram group became a supergroup: set TELEGRAM_CHAT_ID={} (used until the next restart)", chatId);
                return Attempt.retry(Duration.ZERO, problem);
            }
            if (response.statusCode() == 429) {
                long seconds = Math.clamp(parameters.path("retry_after").asLong(1), 1, MAX_RETRY_AFTER_SECONDS);
                return Attempt.retry(Duration.ofSeconds(seconds), problem);
            }
            // Other 4xx answers (bad token, bot removed from the group, chat not found) do not get better by retrying.
            return response.statusCode() >= 500 ? Attempt.retry(retryDelay, problem) : Attempt.failed(problem);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Attempt.failed("interrupted");
        } catch (ExecutionException | TimeoutException | IOException | RuntimeException ex) {
            Throwable cause = ex instanceof ExecutionException && ex.getCause() != null ? ex.getCause() : ex;
            return Attempt.retry(retryDelay, redact(cause.getClass().getSimpleName() + ": " + cause.getMessage()));
        }
    }

    private JsonNode parse(String body) {
        try {
            JsonNode node = json.readTree(body);
            return node == null ? MissingNode.getInstance() : node;
        } catch (IOException ex) {
            return MissingNode.getInstance();
        }
    }

    private String redact(String value) {
        return value.replace(token, "***");
    }
}
