package app.warmdrive;

/** Outcome of one pledge attempt. */
public sealed interface PledgeResult {

    /** The pledge was stored and the need's remaining count went down. */
    record Created(Pledge pledge) implements PledgeResult {
    }

    /** The same idempotency key was used before; nothing changed. */
    record Replayed(Pledge pledge) implements PledgeResult {
    }

    /** Fewer items are still open than the donor offered. */
    record NotEnough(int remaining) implements PledgeResult {
    }

    record NoSuchNeed() implements PledgeResult {
    }
}
