package com.gocavgo.delivary.dto.nexid;

/** NexID API failure. Never carry credential, receipt, token, or JWT text. */
public class NexIdException extends RuntimeException {

    private final int statusCode;
    private final String errorCode;

    public NexIdException(int statusCode, String errorCode, String safeMessage) {
        super(safeMessage);
        this.statusCode = statusCode;
        this.errorCode = errorCode;
    }

    public int statusCode() {
        return statusCode;
    }

    public String errorCode() {
        return errorCode;
    }

    public boolean isClientError() {
        return statusCode >= 400 && statusCode < 500;
    }
}
