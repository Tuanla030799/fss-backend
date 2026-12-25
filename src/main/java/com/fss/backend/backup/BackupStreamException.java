package com.fss.backend.backup;

/** The backup failed after part of the archive was sent: the connection must be cut, not completed. */
class BackupStreamException extends RuntimeException {
    BackupStreamException(String message, Throwable cause) {
        super(message, cause);
    }
}
