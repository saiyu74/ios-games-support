package jp.saiyu.sweather.disaster.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public final class ClockIntegrityInterceptor implements HandlerInterceptor {
    private final ClockIntegrityGuard clockIntegrity;

    public ClockIntegrityInterceptor(ClockIntegrityGuard clockIntegrity) {
        this.clockIntegrity = clockIntegrity;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!request.getRequestURI().startsWith("/v1/")) return true;
        try {
            clockIntegrity.checkedInstant();
            return true;
        } catch (ClockIntegrityGuard.ClockIntegrityException invalidClock) {
            throw ApiException.retryable(HttpStatus.SERVICE_UNAVAILABLE, "clock_integrity_failure", 10,
                    "Server time synchronization is unavailable");
        }
    }
}
