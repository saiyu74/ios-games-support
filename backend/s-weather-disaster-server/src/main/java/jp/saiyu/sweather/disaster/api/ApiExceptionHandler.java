package jp.saiyu.sweather.disaster.api;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import jakarta.validation.ConstraintViolationException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public final class ApiExceptionHandler {
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiProblem> handleApi(ApiException exception, HttpServletRequest request) {
        ApiProblem problem = problem(exception.status(), exception.code(), exception.getMessage(),
                exception.retryable(), exception.recoveryAction(), exception.retryAfterSeconds(),
                exception.details(), request);
        var builder = ResponseEntity.status(exception.status())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (exception.retryAfterSeconds() != null) {
            builder.header(HttpHeaders.RETRY_AFTER, exception.retryAfterSeconds().toString());
        }
        return builder.body(problem);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            ConstraintViolationException.class, MissingRequestHeaderException.class,
            MissingServletRequestParameterException.class, HandlerMethodValidationException.class,
            MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiProblem> handleBadRequest(Exception exception, HttpServletRequest request) {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(
                problem(HttpStatus.BAD_REQUEST, "schema_invalid", "Request schema is invalid",
                        false, RecoveryAction.none, null, Map.of(), request));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiProblem> handleUnexpected(Exception exception, HttpServletRequest request) {
        return ResponseEntity.internalServerError().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(
                problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "The request could not be completed",
                        false, RecoveryAction.none, null, Map.of(), request));
    }

    private ApiProblem problem(HttpStatus status, String code, String title, boolean retryable,
                               RecoveryAction action, Integer retryAfterSeconds,
                               Map<String, Object> details, HttpServletRequest request) {
        Object attribute = request.getAttribute(RequestIdFilter.ATTRIBUTE);
        String requestId = attribute == null ? "unknown" : attribute.toString();
        return new ApiProblem(URI.create("https://saiyu74.github.io/ios-games-support/s-weather/problems/" + code),
                title, status.value(), code, requestId, retryable, action, retryAfterSeconds, details);
    }
}
