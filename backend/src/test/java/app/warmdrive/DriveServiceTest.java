package app.warmdrive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DriveServiceTest {

    private static final String CODE = "test-coordinator";

    private InMemoryStore store;
    private DriveService service;
    private Need blankets;

    @BeforeEach
    void setUp() {
        store = new InMemoryStore();
        service = new DriveService(store, Clock.fixed(Instant.parse("2026-12-18T10:00:00Z"), ZoneOffset.UTC), CODE);
        blankets = service.createNeed(CODE, "Night shelter", "Jaipur", "Blankets", 50);
    }

    @Test
    void pledgeTakesItemsFromRemaining() {
        var result = service.pledge(blankets.id(), "key-00000001", "Asha", 20);

        assertInstanceOf(PledgeResult.Created.class, result);
        Need need = service.getNeed(blankets.id()).need();
        assertEquals(30, need.remaining());
        assertEquals(20, need.pledged());
    }

    @Test
    void pledgingMoreThanRemainingIsRefusedAndChangesNothing() {
        service.pledge(blankets.id(), "key-00000001", "Asha", 40);

        var result = service.pledge(blankets.id(), "key-00000002", "Ravi", 40);

        assertEquals(new PledgeResult.NotEnough(10), result);
        assertEquals(10, service.getNeed(blankets.id()).need().remaining());
        assertEquals(1, service.getNeed(blankets.id()).pledges().size());
    }

    @Test
    void retryWithSameKeyDoesNotPledgeTwice() {
        var first = service.pledge(blankets.id(), "key-00000001", "Asha", 20);
        var retry = service.pledge(blankets.id(), "key-00000001", "Asha", 20);

        assertInstanceOf(PledgeResult.Replayed.class, retry);
        assertEquals(((PledgeResult.Created) first).pledge(), ((PledgeResult.Replayed) retry).pledge());
        assertEquals(30, service.getNeed(blankets.id()).need().remaining());
    }

    @Test
    void concurrentDonorsNeverOverPledge() throws Exception {
        // 100 donors each offer 1 blanket at the same moment; only 50 are needed.
        int donors = 100;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PledgeResult>> results = new ArrayList<>();
        for (int i = 0; i < donors; i++) {
            String key = "race-%08d".formatted(i);
            results.add(pool.submit(() -> {
                start.await();
                return service.pledge(blankets.id(), key, "Donor", 1);
            }));
        }
        start.countDown();
        int created = 0;
        int refused = 0;
        for (Future<PledgeResult> f : results) {
            switch (f.get()) {
                case PledgeResult.Created c -> created++;
                case PledgeResult.NotEnough n -> refused++;
                default -> throw new AssertionError("unexpected result");
            }
        }
        pool.shutdown();

        assertEquals(50, created);
        assertEquals(50, refused);
        assertEquals(0, service.getNeed(blankets.id()).need().remaining());
    }

    @Test
    void deliveringCountsTowardsDelivered() {
        var pledge = ((PledgeResult.Created) service.pledge(blankets.id(), "key-00000001", "Asha", 20)).pledge();

        service.advance(CODE, blankets.id(), pledge.id(), "picked_up");
        service.advance(CODE, blankets.id(), pledge.id(), "DELIVERED");

        Need need = service.getNeed(blankets.id()).need();
        assertEquals(20, need.delivered());
        assertEquals(30, need.remaining());
    }

    @Test
    void cancellingGivesItemsBack() {
        var pledge = ((PledgeResult.Created) service.pledge(blankets.id(), "key-00000001", "Asha", 20)).pledge();

        service.advance(CODE, blankets.id(), pledge.id(), "CANCELLED");

        assertEquals(50, service.getNeed(blankets.id()).need().remaining());
    }

    @Test
    void cannotSkipPickupOrReopenFinishedPledges() {
        var pledge = ((PledgeResult.Created) service.pledge(blankets.id(), "key-00000001", "Asha", 20)).pledge();

        var skip = assertThrows(ApiException.class,
                () -> service.advance(CODE, blankets.id(), pledge.id(), "DELIVERED"));
        assertEquals(409, skip.status());

        service.advance(CODE, blankets.id(), pledge.id(), "CANCELLED");
        var reopen = assertThrows(ApiException.class,
                () -> service.advance(CODE, blankets.id(), pledge.id(), "PICKED_UP"));
        assertEquals(409, reopen.status());
        assertEquals(50, service.getNeed(blankets.id()).need().remaining());
    }

    @Test
    void coordinatorActionsNeedTheCode() {
        var pledge = ((PledgeResult.Created) service.pledge(blankets.id(), "key-00000001", "Asha", 20)).pledge();

        assertEquals(403, assertThrows(ApiException.class,
                () -> service.createNeed("wrong-code", "Org", "City", "Item", 5)).status());
        assertEquals(403, assertThrows(ApiException.class,
                () -> service.advance(null, blankets.id(), pledge.id(), "PICKED_UP")).status());
    }

    @Test
    void rejectsBadInput() {
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.pledge(blankets.id(), "short", "Asha", 1)).status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.pledge(blankets.id(), "key-00000001", "Asha", 0)).status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.pledge(blankets.id(), "key-00000001", "Asha", null)).status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.createNeed(CODE, " ", "City", "Item", 5)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> service.getNeed("../etc")).status());
        assertEquals(new PledgeResult.NoSuchNeed(), service.pledge("missing", "key-00000001", null, 1));
    }

    @Test
    void blankDonorIsAnonymous() {
        var pledge = ((PledgeResult.Created) service.pledge(blankets.id(), "key-00000001", "  ", 1)).pledge();
        assertEquals("Anonymous", pledge.donor());
    }
}
