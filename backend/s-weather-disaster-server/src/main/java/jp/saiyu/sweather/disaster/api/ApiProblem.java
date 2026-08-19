package jp.saiyu.sweather.disaster.api;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

public record ApiProblem(
        URI type,
        String title,
        int status,
        String code,
        String requestID,
        boolean retryable,
        RecoveryAction recoveryAction,
        Integer retryAfterSeconds,
        @JsonIgnore Map<String, Object> additional) {
    public ApiProblem {
        additional = additional == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(additional));
    }

    @JsonAnyGetter
    public Map<String, Object> additionalProperties() {
        return additional;
    }
}
