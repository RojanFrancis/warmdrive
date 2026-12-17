package app.warmdrive;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

/**
 * DynamoDB storage. Two tables: needs (key {@code id}) and pledges (key {@code needId} + {@code pledgeId}).
 *
 * <p>A pledge is one transaction of two writes:
 * <ol>
 *   <li>on the need: {@code remaining = remaining - q}, only if {@code remaining >= q};</li>
 *   <li>on the pledge: put it, only if no pledge with this id exists yet (the idempotency key).</li>
 * </ol>
 * DynamoDB applies both or neither, so concurrent donors can never take more than {@code remaining},
 * and a retried request can never pledge twice.
 */
public final class DynamoStore implements Store {

    private static final String CONDITIONAL_CHECK_FAILED = "ConditionalCheckFailed";
    private static final String TRANSACTION_CONFLICT = "TransactionConflict";
    private static final int MAX_ATTEMPTS = 8;

    private final DynamoDbClient db;
    private final String needsTable;
    private final String pledgesTable;

    public DynamoStore(DynamoDbClient db, String needsTable, String pledgesTable) {
        this.db = db;
        this.needsTable = needsTable;
        this.pledgesTable = pledgesTable;
    }

    @Override
    public void createNeed(Need need) {
        db.putItem(PutItemRequest.builder()
                .tableName(needsTable)
                .item(needItem(need))
                .conditionExpression("attribute_not_exists(id)")
                .build());
    }

    @Override
    public List<Need> listNeeds() {
        List<Need> needs = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            var page = db.scan(ScanRequest.builder().tableName(needsTable).exclusiveStartKey(startKey).build());
            page.items().forEach(item -> needs.add(toNeed(item)));
            startKey = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        needs.sort(Comparator.comparingLong(Need::createdAt).reversed());
        return needs;
    }

    @Override
    public Optional<Need> findNeed(String needId) {
        var item = db.getItem(GetItemRequest.builder()
                .tableName(needsTable)
                .key(Map.of("id", s(needId)))
                .consistentRead(true)
                .build()).item();
        return item == null || item.isEmpty() ? Optional.empty() : Optional.of(toNeed(item));
    }

    @Override
    public List<Pledge> listPledges(String needId) {
        List<Pledge> result = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            var page = db.query(QueryRequest.builder()
                    .tableName(pledgesTable)
                    .keyConditionExpression("needId = :n")
                    .expressionAttributeValues(Map.of(":n", s(needId)))
                    .consistentRead(true)
                    .exclusiveStartKey(startKey)
                    .build());
            page.items().forEach(item -> result.add(toPledge(item)));
            startKey = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        result.sort(Comparator.comparingLong(Pledge::createdAt));
        return result;
    }

    @Override
    public Optional<Pledge> findPledge(String needId, String pledgeId) {
        var item = db.getItem(GetItemRequest.builder()
                .tableName(pledgesTable)
                .key(pledgeKey(needId, pledgeId))
                .consistentRead(true)
                .build()).item();
        return item == null || item.isEmpty() ? Optional.empty() : Optional.of(toPledge(item));
    }

    @Override
    public PledgeResult pledge(String needId, String pledgeId, String donor, int quantity, long now) {
        Pledge pledge = new Pledge(needId, pledgeId, donor, quantity, PledgeStatus.PLEDGED, now);
        var takeItems = Update.builder()
                .tableName(needsTable)
                .key(Map.of("id", s(needId)))
                .updateExpression("SET remaining = remaining - :q")
                .conditionExpression("attribute_exists(id) AND remaining >= :q")
                .expressionAttributeValues(Map.of(":q", n(quantity)))
                .build();
        var putPledge = Put.builder()
                .tableName(pledgesTable)
                .item(pledgeItem(pledge))
                .conditionExpression("attribute_not_exists(pledgeId)")
                .build();
        try {
            transact(List.of(
                    TransactWriteItem.builder().update(takeItems).build(),
                    TransactWriteItem.builder().put(putPledge).build()));
            return new PledgeResult.Created(pledge);
        } catch (TransactionCanceledException e) {
            List<CancellationReason> reasons = e.cancellationReasons();
            if (failed(reasons, 1)) {
                // Same idempotency key seen before: hand back the original pledge.
                return findPledge(needId, pledgeId)
                        .<PledgeResult>map(PledgeResult.Replayed::new)
                        .orElseThrow(() -> e);
            }
            if (failed(reasons, 0)) {
                return findNeed(needId)
                        .<PledgeResult>map(need -> new PledgeResult.NotEnough(need.remaining()))
                        .orElseGet(PledgeResult.NoSuchNeed::new);
            }
            throw e; // still conflicting after every retry: the caller may retry with the same key
        }
    }

    @Override
    public boolean advance(Pledge pledge, PledgeStatus from, PledgeStatus to) {
        var movePledge = Update.builder()
                .tableName(pledgesTable)
                .key(pledgeKey(pledge.needId(), pledge.id()))
                .updateExpression("SET #s = :to")
                .conditionExpression("#s = :from")
                .expressionAttributeNames(Map.of("#s", "status"))
                .expressionAttributeValues(Map.of(":to", s(to.name()), ":from", s(from.name())))
                .build();
        List<TransactWriteItem> writes = new ArrayList<>();
        writes.add(TransactWriteItem.builder().update(movePledge).build());
        if (to == PledgeStatus.DELIVERED) {
            writes.add(TransactWriteItem.builder().update(addToNeed(pledge.needId(), "delivered", pledge.quantity()))
                    .build());
        } else if (to == PledgeStatus.CANCELLED) {
            writes.add(TransactWriteItem.builder().update(addToNeed(pledge.needId(), "remaining", pledge.quantity()))
                    .build());
        }
        try {
            transact(writes);
            return true;
        } catch (TransactionCanceledException e) {
            if (failed(e.cancellationReasons(), 0)) {
                return false;
            }
            throw e;
        }
    }

    private Update addToNeed(String needId, String attribute, int amount) {
        return Update.builder()
                .tableName(needsTable)
                .key(Map.of("id", s(needId)))
                .updateExpression("SET #a = #a + :q")
                .conditionExpression("attribute_exists(id)")
                .expressionAttributeNames(Map.of("#a", attribute))
                .expressionAttributeValues(Map.of(":q", n(amount)))
                .build();
    }

    /**
     * Runs a transaction, retrying while DynamoDB cancels it only because another transaction was
     * touching the same need at that moment (TransactionConflict). That happens a lot when many donors
     * pledge to one need at once. Retrying is safe: the conditions are checked again on every attempt,
     * and the pledge id stops a retry from pledging twice.
     */
    private void transact(List<TransactWriteItem> writes) {
        var request = TransactWriteItemsRequest.builder().transactItems(writes).build();
        for (int attempt = 1; ; attempt++) {
            try {
                db.transactWriteItems(request);
                return;
            } catch (TransactionCanceledException e) {
                if (attempt >= MAX_ATTEMPTS || !onlyConflicts(e.cancellationReasons())) {
                    throw e;
                }
                sleep(ThreadLocalRandom.current().nextLong(10, 25L * attempt));
            }
        }
    }

    private static boolean onlyConflicts(List<CancellationReason> reasons) {
        if (reasons == null || reasons.isEmpty()) {
            return false;
        }
        boolean conflict = false;
        for (CancellationReason reason : reasons) {
            String code = reason.code();
            if (TRANSACTION_CONFLICT.equals(code)) {
                conflict = true;
            } else if (code != null && !"None".equals(code)) {
                return false;
            }
        }
        return conflict;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static boolean failed(List<CancellationReason> reasons, int index) {
        return reasons != null && reasons.size() > index
                && CONDITIONAL_CHECK_FAILED.equals(reasons.get(index).code());
    }

    private static Map<String, AttributeValue> needItem(Need need) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("id", s(need.id()));
        item.put("org", s(need.org()));
        item.put("city", s(need.city()));
        item.put("item", s(need.item()));
        item.put("quantity", n(need.quantity()));
        item.put("remaining", n(need.remaining()));
        item.put("delivered", n(need.delivered()));
        item.put("createdAt", n(need.createdAt()));
        return item;
    }

    private static Need toNeed(Map<String, AttributeValue> item) {
        return new Need(
                item.get("id").s(),
                item.get("org").s(),
                item.get("city").s(),
                item.get("item").s(),
                Integer.parseInt(item.get("quantity").n()),
                Integer.parseInt(item.get("remaining").n()),
                Integer.parseInt(item.get("delivered").n()),
                Long.parseLong(item.get("createdAt").n()));
    }

    private static Map<String, AttributeValue> pledgeKey(String needId, String pledgeId) {
        return Map.of("needId", s(needId), "pledgeId", s(pledgeId));
    }

    private static Map<String, AttributeValue> pledgeItem(Pledge pledge) {
        Map<String, AttributeValue> item = new HashMap<>(pledgeKey(pledge.needId(), pledge.id()));
        item.put("donor", s(pledge.donor()));
        item.put("quantity", n(pledge.quantity()));
        item.put("status", s(pledge.status().name()));
        item.put("createdAt", n(pledge.createdAt()));
        return item;
    }

    private static Pledge toPledge(Map<String, AttributeValue> item) {
        return new Pledge(
                item.get("needId").s(),
                item.get("pledgeId").s(),
                item.get("donor").s(),
                Integer.parseInt(item.get("quantity").n()),
                PledgeStatus.valueOf(item.get("status").s()),
                Long.parseLong(item.get("createdAt").n()));
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }
}
