package app.warmdrive;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Store for tests and local runs. One lock gives the same all-or-nothing behaviour as a DynamoDB transaction. */
public final class InMemoryStore implements Store {

    private final Map<String, Need> needs = new LinkedHashMap<>();
    private final Map<String, Map<String, Pledge>> pledges = new LinkedHashMap<>();

    @Override
    public synchronized void createNeed(Need need) {
        needs.put(need.id(), need);
        pledges.put(need.id(), new LinkedHashMap<>());
    }

    @Override
    public synchronized List<Need> listNeeds() {
        List<Need> all = new ArrayList<>(needs.values());
        all.sort(Comparator.comparingLong(Need::createdAt).reversed());
        return all;
    }

    @Override
    public synchronized Optional<Need> findNeed(String needId) {
        return Optional.ofNullable(needs.get(needId));
    }

    @Override
    public synchronized List<Pledge> listPledges(String needId) {
        return new ArrayList<>(pledges.getOrDefault(needId, Map.of()).values());
    }

    @Override
    public synchronized Optional<Pledge> findPledge(String needId, String pledgeId) {
        return Optional.ofNullable(pledges.getOrDefault(needId, Map.of()).get(pledgeId));
    }

    @Override
    public synchronized PledgeResult pledge(String needId, String pledgeId, String donor, int quantity, long now) {
        Need need = needs.get(needId);
        if (need == null) {
            return new PledgeResult.NoSuchNeed();
        }
        Pledge existing = pledges.get(needId).get(pledgeId);
        if (existing != null) {
            return new PledgeResult.Replayed(existing);
        }
        if (need.remaining() < quantity) {
            return new PledgeResult.NotEnough(need.remaining());
        }
        needs.put(needId, withCounts(need, need.remaining() - quantity, need.delivered()));
        Pledge pledge = new Pledge(needId, pledgeId, donor, quantity, PledgeStatus.PLEDGED, now);
        pledges.get(needId).put(pledgeId, pledge);
        return new PledgeResult.Created(pledge);
    }

    @Override
    public synchronized boolean advance(Pledge pledge, PledgeStatus from, PledgeStatus to) {
        Pledge current = pledges.getOrDefault(pledge.needId(), Map.of()).get(pledge.id());
        if (current == null || current.status() != from) {
            return false;
        }
        Need need = needs.get(pledge.needId());
        if (to == PledgeStatus.DELIVERED) {
            needs.put(need.id(), withCounts(need, need.remaining(), need.delivered() + current.quantity()));
        } else if (to == PledgeStatus.CANCELLED) {
            needs.put(need.id(), withCounts(need, need.remaining() + current.quantity(), need.delivered()));
        }
        pledges.get(pledge.needId()).put(pledge.id(), new Pledge(current.needId(), current.id(), current.donor(),
                current.quantity(), to, current.createdAt()));
        return true;
    }

    private static Need withCounts(Need need, int remaining, int delivered) {
        return new Need(need.id(), need.org(), need.city(), need.item(), need.quantity(), remaining, delivered,
                need.createdAt());
    }
}
