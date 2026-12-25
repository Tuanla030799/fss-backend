package com.fss.backend.notification;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.core.AppenderBase;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Forwards every ERROR log line (application and framework) to the notifier. */
final class ErrorLogAppender extends AppenderBase<ILoggingEvent> {
    private static final String APPLICATION_PACKAGE = "com.fss.backend.";
    /** Problems of the notifier itself must not be announced through the notifier. */
    private static final String OWN_PACKAGE = ErrorLogAppender.class.getPackageName() + ".";
    private static final int MAX_FRAMES = 3;

    private final Consumer<ErrorEvent> target;

    ErrorLogAppender(Consumer<ErrorEvent> target) {
        this.target = target;
        setName("TELEGRAM_ERRORS");
    }

    @Override
    protected void append(ILoggingEvent event) {
        if (!event.getLevel().isGreaterOrEqual(Level.ERROR) || event.getLoggerName().startsWith(OWN_PACKAGE)) return;
        try {
            target.accept(toErrorEvent(event));
        } catch (RuntimeException ignored) {
            // Logging must never fail because a notification could not be prepared.
        }
    }

    static ErrorEvent toErrorEvent(ILoggingEvent event) {
        IThrowableProxy thrown = event.getThrowableProxy();
        IThrowableProxy root = thrown;
        while (root != null && root.getCause() != null && root.getCause() != root) root = root.getCause();
        return new ErrorEvent(event.getLoggerName(), event.getMessage(), event.getFormattedMessage(),
                describe(thrown), root == thrown ? null : describe(root), frames(root, thrown));
    }

    private static String describe(IThrowableProxy thrown) {
        if (thrown == null) return null;
        String name = thrown.getClassName().substring(thrown.getClassName().lastIndexOf('.') + 1);
        return thrown.getMessage() == null ? name : name + ": " + thrown.getMessage();
    }

    /** Frames of our own code, from the root cause first (that is where the failure happened); else the top frames. */
    private static List<String> frames(IThrowableProxy root, IThrowableProxy thrown) {
        List<String> frames = new ArrayList<>();
        if (thrown == null) return frames;
        for (IThrowableProxy source : root == thrown ? List.of(thrown) : List.of(root, thrown)) {
            for (StackTraceElementProxy frame : source.getStackTraceElementProxyArray()) {
                if (frames.size() == MAX_FRAMES) return frames;
                String text = frame.getSTEAsString();
                if (frame.getStackTraceElement().getClassName().startsWith(APPLICATION_PACKAGE) && !frames.contains(text)) {
                    frames.add(text);
                }
            }
        }
        StackTraceElementProxy[] top = root.getStackTraceElementProxyArray();
        for (int i = 0; frames.isEmpty() && i < Math.min(2, top.length); i++) frames.add(top[i].getSTEAsString());
        return frames;
    }
}
