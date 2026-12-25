package com.fss.backend.notification;

import ch.qos.logback.classic.LoggerContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fss.backend.sales.order.OrderDetail;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Tells the shop's Telegram group about new orders, backup downloads and every ERROR log line. Off unless both the
 * bot token and the chat id are set.
 *
 * <p>Messages are sent by one background thread from a bounded queue, so a slow or unreachable Telegram never delays
 * a customer's request, and a burst cannot exhaust memory: when the queue is full, new messages are dropped.
 */
@Service
public class TelegramNotifier {
    private static final Logger log = LoggerFactory.getLogger(TelegramNotifier.class);
    private static final int QUEUE_CAPACITY = 100;
    private static final Duration RETRY_DELAY = Duration.ofSeconds(3);
    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(8);

    private final ZoneId zone;
    private final ErrorThrottle throttle;
    /** Null when notifications are off. */
    private final TelegramClient client;
    private final ThreadPoolExecutor worker;
    private ErrorLogAppender appender;

    public TelegramNotifier(ObjectMapper json,
                            @Value("${app.telegram.bot-token}") String botToken,
                            @Value("${app.telegram.chat-id}") String chatId,
                            @Value("${app.telegram.api-base-url}") String apiBaseUrl,
                            @Value("${app.telegram.error-cooldown}") Duration errorCooldown,
                            @Value("${app.telegram.max-errors-per-hour}") int maxErrorsPerHour,
                            @Value("${app.time-zone}") String timeZone) {
        this.zone = ZoneId.of(timeZone);
        this.throttle = new ErrorThrottle(Clock.systemUTC(), errorCooldown, maxErrorsPerHour);
        this.client = createClient(json, apiBaseUrl.trim(), botToken.trim(), chatId.trim());
        this.worker = client == null ? null : new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY), task -> {
                    Thread thread = new Thread(task, "telegram-notifier");
                    thread.setDaemon(true);
                    return thread;
                }, (task, executor) -> log.warn("Telegram notification dropped: the queue is full or the app is stopping"));
    }

    private static TelegramClient createClient(ObjectMapper json, String apiBaseUrl, String botToken, String chatId) {
        if (botToken.isEmpty() && chatId.isEmpty()) return null;
        if (botToken.isEmpty() || chatId.isEmpty()) {
            log.warn("Telegram notifications are off: set both TELEGRAM_BOT_TOKEN and TELEGRAM_CHAT_ID");
            return null;
        }
        try {
            return new TelegramClient(json, apiBaseUrl, botToken, chatId, RETRY_DELAY);
        } catch (IllegalArgumentException ex) {
            log.warn("Telegram notifications are off: {}", ex.getMessage());
            return null;
        }
    }

    public boolean enabled() {
        return client != null;
    }

    /** Call only after the order is committed. Never throws and never blocks on the network. */
    public void orderCreated(OrderDetail order) {
        if (client == null) return;
        try {
            enqueue(TelegramMessages.newOrder(order, zone));
        } catch (RuntimeException ex) {
            log.warn("Could not prepare the Telegram message of an order: {}", ex.toString());
        }
    }

    /**
     * A backup holds every customer and admin account, so the owner should hear about each download: one they do not
     * recognise means an admin account is in the wrong hands. Never throws and never blocks on the network.
     */
    public void backupDownloaded(String what, String account, String clientAddress) {
        if (client == null) return;
        try {
            enqueue(TelegramMessages.backupDownloaded(what, account, clientAddress, Instant.now(), zone));
        } catch (RuntimeException ex) {
            log.warn("Could not prepare the Telegram message of a backup download: {}", ex.toString());
        }
    }

    /**
     * Backups that reached Google Drive. {@code startedBy} is the admin who pressed the button, {@code null} for the
     * automatic run; {@code files} maps each uploaded file to its size in bytes, in upload order.
     */
    public void backupUploaded(String startedBy, Map<String, Long> files) {
        if (client == null) return;
        try {
            enqueue(TelegramMessages.backupUploaded(startedBy, files, Instant.now(), zone));
        } catch (RuntimeException ex) {
            log.warn("Could not prepare the Telegram message of a Drive backup: {}", ex.toString());
        }
    }

    void errorLogged(ErrorEvent event) {
        ErrorThrottle.Decision decision = throttle.check(event.key());
        if (decision.send()) enqueue(TelegramMessages.error(event, decision, zone));
    }

    private void enqueue(String text) {
        worker.execute(() -> client.send(text));
    }

    @PostConstruct
    void start() {
        if (client == null) return;
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            appender = new ErrorLogAppender(this::errorLogged);
            appender.setContext(context);
            appender.start();
            context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(appender);
        }
        log.info("Telegram notifications are on (new orders, backup downloads and errors)");
    }

    @PreDestroy
    void stop() throws InterruptedException {
        if (client == null) return;
        if (appender != null && LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).detachAppender(appender);
            appender.stop();
        }
        // Give an order placed just before a restart the chance to be announced.
        worker.shutdown();
        if (!worker.awaitTermination(SHUTDOWN_GRACE.toMillis(), TimeUnit.MILLISECONDS)) worker.shutdownNow();
    }
}
