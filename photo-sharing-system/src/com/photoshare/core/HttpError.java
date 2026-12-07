package com.photoshare.core;

/** A failure that maps directly onto an HTTP status code. */
public class HttpError extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public final int status;

    public HttpError(int status, String message) {
        super(message);
        this.status = status;
    }
}
