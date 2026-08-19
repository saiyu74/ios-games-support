package jp.saiyu.sweather.disaster.config;

import java.time.Clock;
import jp.saiyu.sweather.disaster.domain.DisasterKind;
import jp.saiyu.sweather.disaster.persistence.CategoryHaltRepository;
import jp.saiyu.sweather.disaster.security.CategoryClearApprovalVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** One-shot, two-person-reviewed command for resuming only future matching after an invariant halt. */
@Component
public final class CategoryHaltManagementCommand implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(CategoryHaltManagementCommand.class);
    private static final String CATEGORY = "sweather.management.clear-category";
    private static final String OPERATOR = "sweather.management.operator-approval";
    private static final String APPROVER = "sweather.management.approver-approval";
    private final CategoryHaltRepository halts;
    private final CategoryClearApprovalVerifier approvals;
    private final Clock clock;

    public CategoryHaltManagementCommand(CategoryHaltRepository halts, CategoryClearApprovalVerifier approvals,
                                         Clock clock) {
        this.halts = halts;
        this.approvals = approvals;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        if (!arguments.containsOption(CATEGORY)) return;
        DisasterKind category = DisasterKind.valueOf(single(arguments, CATEGORY));
        byte[] sourceHash = halts.activeSourceHash(category).orElseThrow(
                () -> new IllegalStateException("Category is not currently halted: " + category));
        var operator = approvals.verifyOperator(single(arguments, OPERATOR), category, sourceHash);
        var approver = approvals.verifyApprover(single(arguments, APPROVER), category, sourceHash);
        if (java.util.Arrays.equals(operator.keyFingerprint(), approver.keyFingerprint())) {
            throw new IllegalArgumentException("Operator and approver keys must be distinct");
        }
        if (!halts.reviewedClear(category, sourceHash, operator, approver, clock.instant())) {
            throw new IllegalStateException("Category is not currently halted: " + category);
        }
        log.warn("Reviewed delivery category halt cleared category={}; stopped-period events were not backfilled",
                category);
    }

    private String single(ApplicationArguments arguments, String name) {
        var values = arguments.getOptionValues(name);
        if (values == null || values.size() != 1 || values.getFirst().isBlank()) {
            throw new IllegalArgumentException("Exactly one non-blank --" + name + " is required");
        }
        return values.getFirst();
    }
}
