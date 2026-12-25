package com.fss.backend.backup;

import java.io.IOException;

/** Writing to the browser failed: the admin cancelled the download or lost the connection. */
class ClientGoneException extends IOException {
    ClientGoneException(IOException cause) {
        super(cause);
    }
}
