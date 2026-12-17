package app.warmdrive;

/**
 * Something a shelter, hostel or NGO has asked for, e.g. 50 blankets.
 * {@code remaining} is how many are still open for pledges; it never goes below zero.
 */
public record Need(
        String id,
        String org,
        String city,
        String item,
        int quantity,
        int remaining,
        int delivered,
        long createdAt) {

    public int pledged() {
        return quantity - remaining;
    }
}
