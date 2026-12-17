package app.warmdrive;

import java.util.List;
import java.util.Optional;

/**
 * Storage for needs and pledges. Implementations must make {@link #pledge} and
 * {@link #advance} atomic: two donors racing for the last items can never both win.
 */
public interface Store {

    void createNeed(Need need);

    List<Need> listNeeds();

    Optional<Need> findNeed(String needId);

    List<Pledge> listPledges(String needId);

    Optional<Pledge> findPledge(String needId, String pledgeId);

    PledgeResult pledge(String needId, String pledgeId, String donor, int quantity, long now);

    /**
     * Moves a pledge from {@code from} to {@code to}. Returns false if the pledge is no
     * longer in {@code from} (someone else moved it first). Delivering adds to the need's
     * delivered count; cancelling gives the items back to {@code remaining}.
     */
    boolean advance(Pledge pledge, PledgeStatus from, PledgeStatus to);
}
