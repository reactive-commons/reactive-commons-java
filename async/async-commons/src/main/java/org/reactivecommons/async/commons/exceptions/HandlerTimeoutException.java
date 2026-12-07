package org.reactivecommons.async.commons.exceptions;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * The handler of a message did not complete within the {@code handlerTimeout} of its listener. Still a
 * {@link TimeoutException} for the error reporters, but distinguishable from a timeout raised by the handler itself.
 */
public class HandlerTimeoutException extends TimeoutException {

    public HandlerTimeoutException(Duration handlerTimeout) {
        super("The handler did not complete within the handlerTimeout of " + handlerTimeout);
    }
}
