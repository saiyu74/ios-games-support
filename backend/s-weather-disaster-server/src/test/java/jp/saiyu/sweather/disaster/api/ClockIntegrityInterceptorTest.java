package jp.saiyu.sweather.disaster.api;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jp.saiyu.sweather.disaster.config.ClockIntegrityGuard;
import org.junit.jupiter.api.Test;

class ClockIntegrityInterceptorTest {
    @Test
    void clockFailureRejectsApiBeforeControllerCanMutateState() {
        ClockIntegrityGuard guard = mock(ClockIntegrityGuard.class);
        when(guard.checkedInstant()).thenThrow(new ClockIntegrityGuard.ClockIntegrityException("clock failure"));
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRequestURI()).thenReturn("/v1/installations");
        ClockIntegrityInterceptor interceptor = new ClockIntegrityInterceptor(guard);

        assertThatThrownBy(() -> interceptor.preHandle(request, mock(HttpServletResponse.class), new Object()))
                .isInstanceOfSatisfying(ApiException.class, problem -> {
                    org.assertj.core.api.Assertions.assertThat(problem.status().value()).isEqualTo(503);
                    org.assertj.core.api.Assertions.assertThat(problem.code()).isEqualTo("clock_integrity_failure");
                    org.assertj.core.api.Assertions.assertThat(problem.retryable()).isTrue();
                });
    }
}
