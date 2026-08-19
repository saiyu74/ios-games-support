package jp.saiyu.sweather.disaster.api;

import java.util.Map;
import org.springframework.http.HttpStatus;

public final class ApiException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final boolean retryable;
    private final RecoveryAction recoveryAction;
    private final Integer retryAfterSeconds;
    private final Map<String, Object> details;

    public ApiException(HttpStatus status, String code, String message, boolean retryable,
                        RecoveryAction recoveryAction, Integer retryAfterSeconds,
                        Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
        this.recoveryAction = recoveryAction;
        this.retryAfterSeconds = retryAfterSeconds;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public static ApiException of(HttpStatus status, String code, RecoveryAction action, String message) {
        return new ApiException(status, code, message, false, action, null, Map.of());
    }

    public static ApiException retryable(HttpStatus status, String code, int retryAfterSeconds, String message) {
        return new ApiException(status, code, message, true, RecoveryAction.retry, retryAfterSeconds, Map.of());
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public boolean retryable() { return retryable; }
    public RecoveryAction recoveryAction() { return recoveryAction; }
    public Integer retryAfterSeconds() { return retryAfterSeconds; }
    public Map<String, Object> details() { return details; }
}
