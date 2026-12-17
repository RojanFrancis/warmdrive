package app.warmdrive;

public record Pledge(
        String needId,
        String id,
        String donor,
        int quantity,
        PledgeStatus status,
        long createdAt) {
}
