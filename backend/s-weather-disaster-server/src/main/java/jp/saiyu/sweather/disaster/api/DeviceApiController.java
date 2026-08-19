package jp.saiyu.sweather.disaster.api;

import static jp.saiyu.sweather.disaster.api.DeviceApiModels.*;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Clock;
import java.util.UUID;
import jp.saiyu.sweather.disaster.security.RequestAuthenticator;
import jp.saiyu.sweather.disaster.service.ChallengeService;
import jp.saiyu.sweather.disaster.service.EventQueryService;
import jp.saiyu.sweather.disaster.service.InstallationService;
import jp.saiyu.sweather.disaster.service.IdempotencyService;
import jp.saiyu.sweather.disaster.security.ChallengeRateLimiter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/v1")
public class DeviceApiController {
    private final InstallationService installations;
    private final EventQueryService events;
    private final ChallengeService challenges;
    private final RequestAuthenticator authenticator;
    private final Clock clock;
    private final IdempotencyService idempotency;
    private final ChallengeRateLimiter challengeRateLimiter;

    public DeviceApiController(InstallationService installations, EventQueryService events,
                               ChallengeService challenges, RequestAuthenticator authenticator, Clock clock,
                               IdempotencyService idempotency, ChallengeRateLimiter challengeRateLimiter) {
        this.installations = installations;
        this.events = events;
        this.challenges = challenges;
        this.authenticator = authenticator;
        this.clock = clock;
        this.idempotency = idempotency;
        this.challengeRateLimiter = challengeRateLimiter;
    }

    @GetMapping("/status")
    StatusResponse status(HttpServletRequest request) {
        challengeRateLimiter.acquireStatus(clientSource(request));
        return new StatusResponse("available", clock.instant());
    }

    @PostMapping("/disaster-attest/challenges")
    ChallengeResponse challenge(@Valid @RequestBody ChallengeRequest request, HttpServletRequest servletRequest) {
        challengeRateLimiter.acquire(clientSource(servletRequest), request.installationID());
        return challenges.issue(request);
    }

    @PostMapping("/installations")
    ResponseEntity<InstallationResponse> register(@Valid @RequestBody RegistrationRequest body,
                                                   @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                   HttpServletRequest request) {
        validateIdempotencyKey(idempotencyKey);
        IdempotencyService.Execution<InstallationResponse> execution = authenticator.authenticatedRegistration(
                request, body.installationID(), context ->
                        idempotency.completedReplayMatches(idempotencyKey, "register", body.installationID(), null,
                                new RegistrationEnvelope(body, context.keyIdFingerprint(),
                                        context.challengeFingerprint())),
                context -> idempotency.executeResult(idempotencyKey, "register", body.installationID(), null,
                        new RegistrationEnvelope(body, context.keyIdFingerprint(), context.challengeFingerprint()),
                        201, InstallationResponse.class, () -> installations.register(body)));
        var response = ResponseEntity.status(HttpStatus.CREATED)
                .eTag("\"installation-" + execution.value().installationRevision() + "\"");
        if (execution.replayed()) response.header("Idempotency-Replayed", "true");
        return response.body(execution.value());
    }

    @GetMapping("/installations/{id}")
    ResponseEntity<InstallationResponse> installation(@PathVariable UUID id, HttpServletRequest request) {
        InstallationResponse result = authenticator.authenticated(request, id, context -> installations.get(id));
        var response = ResponseEntity.ok().eTag("\"installation-" + result.installationRevision() + "\"");
        if (result.subscriptionRevision() != null) {
            response.header("Subscription-ETag", "\"subscription-" + result.subscriptionRevision() + "\"");
        }
        return response.body(result);
    }

    @PutMapping("/installations/{id}/token")
    ResponseEntity<InstallationResponse> updateToken(@PathVariable UUID id,
                                                      @Valid @RequestBody TokenUpdateRequest body,
                                                      @RequestHeader(HttpHeaders.IF_MATCH) String ifMatch,
                                                      @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                      HttpServletRequest request) {
        validateIdempotencyKey(idempotencyKey);
        long revision = installationRevision(ifMatch);
        InstallationResponse result = authenticator.authenticated(request, id, context ->
                idempotency.execute(idempotencyKey, "updateToken", id, body.generation(),
                        new MutationEnvelope(body, revision), 200, InstallationResponse.class,
                        () -> installations.updateToken(id, body, revision)));
        return ResponseEntity.ok().eTag("\"installation-" + result.installationRevision() + "\"").body(result);
    }

    @PostMapping("/installations/{id}/subscriptions/prepare")
    ResponseEntity<PrepareResponse> prepare(@PathVariable UUID id,
                                            @Valid @RequestBody SubscriptionRequest body,
                                            @RequestHeader("Idempotency-Key") String idempotencyKey,
                                            HttpServletRequest request) {
        validateIdempotencyKey(idempotencyKey);
        IdempotencyService.Execution<PrepareResponse> execution = authenticator.authenticated(request, id, context ->
                idempotency.executeResult(idempotencyKey, "prepare", id, body.generation(), body,
                        201, PrepareResponse.class, () -> installations.prepare(id, body)));
        var response = ResponseEntity.status(HttpStatus.CREATED)
                .eTag("\"installation-" + execution.value().installationRevision() + "\"")
                .header("Subscription-ETag", "\"subscription-" + execution.value().subscriptionRevision() + "\"");
        if (execution.replayed()) response.header("Idempotency-Replayed", "true");
        return response.body(execution.value());
    }

    @PutMapping("/installations/{id}/subscriptions")
    ResponseEntity<SubscriptionResponse> updateSubscription(@PathVariable UUID id,
                                                             @Valid @RequestBody SubscriptionRequest body,
                                                             @RequestHeader(HttpHeaders.IF_MATCH) String ifMatch,
                                                             @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                             HttpServletRequest request) {
        validateIdempotencyKey(idempotencyKey);
        long revision = subscriptionRevision(ifMatch);
        SubscriptionResponse result = authenticator.authenticated(request, id, context ->
                idempotency.execute(idempotencyKey, "updateSubscription", id, body.generation(),
                        new MutationEnvelope(body, revision), 200, SubscriptionResponse.class,
                        () -> installations.updateSubscription(id, body, revision)));
        return ResponseEntity.ok().eTag("\"subscription-" + result.subscriptionRevision() + "\"").body(result);
    }

    @PostMapping("/installations/{id}/activate")
    ResponseEntity<ActivationResponse> activate(@PathVariable UUID id,
                                                @Valid @RequestBody ActivateRequest body,
                                                @RequestHeader("Idempotency-Key") String idempotencyKey,
                                                HttpServletRequest request) {
        validateIdempotencyKey(idempotencyKey);
        ActivationResponse result = authenticator.authenticated(request, id, context ->
                idempotency.execute(idempotencyKey, "activate", id, body.generation(), body,
                        200, ActivationResponse.class, () -> installations.activate(id, body)));
        return ResponseEntity.ok().eTag("\"installation-" + result.installationRevision() + "\"")
                .header("Subscription-ETag", "\"subscription-" + result.subscriptionRevision() + "\"")
                .body(result);
    }

    @DeleteMapping("/installations/{id}")
    ResponseEntity<Void> delete(@PathVariable UUID id, @Valid @RequestBody DeleteRequest body,
                                @RequestHeader(HttpHeaders.IF_MATCH) String ifMatch,
                                @RequestHeader("Idempotency-Key") String idempotencyKey,
                                HttpServletRequest request) {
        validateIdempotencyKey(idempotencyKey);
        long revision = installationRevision(ifMatch);
        authenticator.authenticated(request, id, context -> {
            idempotency.executeVoid(idempotencyKey, "delete", id, body.generation(),
                    new MutationEnvelope(body, revision), 204, () -> installations.delete(id, body, revision));
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/disaster-events")
    EventPage events(@RequestParam UUID installationID,
                     @RequestParam(required = false) String after,
                     @RequestParam(defaultValue = "100") @Min(1) @Max(100) int limit,
                     HttpServletRequest request) {
        return authenticator.authenticated(request, installationID,
                context -> events.page(installationID, after, limit));
    }

    @GetMapping("/disaster-events/{eventId}")
    EventSummary event(@PathVariable UUID eventId, @RequestParam UUID installationID,
                       @RequestParam(required = false) Integer revision, HttpServletRequest request) {
        return authenticator.authenticated(request, installationID,
                context -> events.detail(installationID, eventId, revision));
    }

    private void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.length() < 43 || idempotencyKey.length() > 256) {
            throw ApiException.of(HttpStatus.BAD_REQUEST, "schema_invalid", RecoveryAction.none,
                    "Idempotency-Key must contain at least 256 bits of encoded entropy");
        }
    }

    private long installationRevision(String value) {
        return parseStrongEtag(value, "installation");
    }

    private long subscriptionRevision(String value) {
        return parseStrongEtag(value, "subscription");
    }

    private long parseStrongEtag(String value, String resource) {
        String prefix = "\"" + resource + "-";
        if (value == null || !value.startsWith(prefix) || !value.endsWith("\"")
                || value.contains(",") || value.startsWith("W/")) {
            throw ApiException.of(HttpStatus.BAD_REQUEST, "schema_invalid", RecoveryAction.none,
                    "A single strong " + resource + " ETag is required");
        }
        try {
            return Long.parseLong(value.substring(prefix.length(), value.length() - 1));
        } catch (NumberFormatException e) {
            throw ApiException.of(HttpStatus.BAD_REQUEST, "schema_invalid", RecoveryAction.none,
                    "ETag revision is invalid");
        }
    }

    private record MutationEnvelope(Object body, long expectedRevision) {}
    private record RegistrationEnvelope(RegistrationRequest body, String keyIdFingerprint,
                                        String challengeFingerprint) {}

    private String clientSource(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        if (("127.0.0.1".equals(remote) || "::1".equals(remote))) {
            String forwarded = request.getHeader("CF-Connecting-IP");
            if (forwarded != null && forwarded.length() <= 64) return forwarded;
        }
        return remote == null ? "unknown" : remote;
    }
}
