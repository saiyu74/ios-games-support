package jp.saiyu.sweather.disaster.normalizer;

/** Signals that an existing semantic event identity was reused for different canonical content. */
public final class EventContentInvariantViolation extends IllegalStateException {
    public EventContentInvariantViolation() {
        super("Event content invariant violation");
    }
}
