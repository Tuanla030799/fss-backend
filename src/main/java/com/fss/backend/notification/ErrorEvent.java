package com.fss.backend.notification;

import java.util.List;

/**
 * One ERROR log line, reduced to what a notification shows.
 *
 * @param pattern the log message before its arguments are filled in; identical for repeats of the same error
 * @param frames  the stack frames closest to the failure, application code first
 */
record ErrorEvent(String logger, String pattern, String message, String exception, String rootCause, List<String> frames) {
    /** Repeats of one error share a key even when ids or other details in the message differ. */
    String key() {
        return logger + '|' + pattern + '|' + (exception == null ? "" : exception.split(":", 2)[0]) + '|'
                + (frames.isEmpty() ? "" : frames.get(0));
    }
}
