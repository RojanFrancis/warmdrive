package app.warmdrive;

import java.util.Set;

public enum PledgeStatus {
    PLEDGED,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    /** The moves a volunteer is allowed to make. Delivered and cancelled are final. */
    public boolean canMoveTo(PledgeStatus next) {
        return switch (this) {
            case PLEDGED -> Set.of(PICKED_UP, CANCELLED).contains(next);
            case PICKED_UP -> next == DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }
}
