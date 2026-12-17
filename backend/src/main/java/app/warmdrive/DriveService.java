package app.warmdrive;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** Business rules: input checks, who may do what, and pledge status moves. Storage is behind {@link Store}. */
public final class DriveService {

    static final int MAX_QUANTITY = 10_000;
    private static final int MAX_TEXT = 80;
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private final Store store;
    private final Clock clock;
    private final byte[] coordinatorCode;

    public DriveService(Store store, Clock clock, String coordinatorCode) {
        if (coordinatorCode == null || coordinatorCode.length() < 8) {
            throw new IllegalArgumentException("coordinator code must be at least 8 characters");
        }
        this.store = store;
        this.clock = clock;
        this.coordinatorCode = coordinatorCode.getBytes(StandardCharsets.UTF_8);
    }

    public record NeedView(Need need, List<Pledge> pledges) {
    }

    public List<Need> listNeeds() {
        return store.listNeeds();
    }

    public NeedView getNeed(String needId) {
        String id = checkId(needId);
        Need need = store.findNeed(id).orElseThrow(() -> new ApiException(404, "No such need"));
        return new NeedView(need, store.listPledges(id));
    }

    public Need createNeed(String code, String org, String city, String item, Integer quantity) {
        requireCoordinator(code);
        int q = checkQuantity(quantity);
        Need need = new Need(UUID.randomUUID().toString(), text("org", org), text("city", city), text("item", item),
                q, q, 0, clock.millis());
        store.createNeed(need);
        return need;
    }

    public PledgeResult pledge(String needId, String idempotencyKey, String donor, Integer quantity) {
        String id = checkId(needId);
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new ApiException(400, "Idempotency-Key header must be 8-64 letters, digits or dashes");
        }
        String name = donor == null || donor.isBlank() ? "Anonymous" : text("donor", donor);
        return store.pledge(id, idempotencyKey, name, checkQuantity(quantity), clock.millis());
    }

    public Pledge advance(String code, String needId, String pledgeId, String status) {
        requireCoordinator(code);
        PledgeStatus to;
        try {
            to = PledgeStatus.valueOf(status == null ? "" : status.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "status must be PICKED_UP, DELIVERED or CANCELLED");
        }
        Pledge pledge = store.findPledge(checkId(needId), checkId(pledgeId))
                .orElseThrow(() -> new ApiException(404, "No such pledge"));
        if (!pledge.status().canMoveTo(to)) {
            throw new ApiException(409, "Cannot move a pledge from " + pledge.status() + " to " + to);
        }
        if (!store.advance(pledge, pledge.status(), to)) {
            throw new ApiException(409, "Pledge was updated by someone else; reload and try again");
        }
        return new Pledge(pledge.needId(), pledge.id(), pledge.donor(), pledge.quantity(), to, pledge.createdAt());
    }

    private void requireCoordinator(String code) {
        byte[] given = code == null ? new byte[0] : code.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(given, coordinatorCode)) {
            throw new ApiException(403, "Coordinator code required");
        }
    }

    private static int checkQuantity(Integer quantity) {
        if (quantity == null || quantity < 1 || quantity > MAX_QUANTITY) {
            throw new ApiException(400, "quantity must be between 1 and " + MAX_QUANTITY);
        }
        return quantity;
    }

    private static String checkId(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new ApiException(404, "Not found");
        }
        return id;
    }

    private static String text(String field, String value) {
        String trimmed = value == null ? "" : value.strip();
        if (trimmed.isEmpty() || trimmed.length() > MAX_TEXT) {
            throw new ApiException(400, field + " must be 1-" + MAX_TEXT + " characters");
        }
        return trimmed;
    }
}
