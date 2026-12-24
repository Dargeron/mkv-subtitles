package com.dargeron.mkvtracks;

import java.io.IOException;

/** A problem described in words that can be shown to the person using the app. */
class MediaException extends IOException {
    MediaException(String message) {
        super(message);
    }

    MediaException(String message, Throwable cause) {
        super(message, cause);
    }
}
