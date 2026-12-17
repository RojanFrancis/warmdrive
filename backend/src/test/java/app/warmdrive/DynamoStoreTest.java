package app.warmdrive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

/** Checks the DynamoDB requests and how failed transactions are read, without a real table. */
class DynamoStoreTest {

    private final List<Object> calls = new ArrayList<>();

    private DynamoStore storeAnswering(Function<Object, Object> answer) {
        DynamoDbClient client = (DynamoDbClient) Proxy.newProxyInstance(
                DynamoDbClient.class.getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("close")) {
                        return null;
                    }
                    calls.add(args[0]);
                    Object result = answer.apply(args[0]);
                    if (result instanceof RuntimeException e) {
                        throw e;
                    }
                    return result;
                });
        return new DynamoStore(client, "needs", "pledges");
    }

    private static TransactionCanceledException cancelled(String... codes) {
        return TransactionCanceledException.builder()
                .cancellationReasons(java.util.Arrays.stream(codes)
                        .map(c -> CancellationReason.builder().code(c).build()).toList())
                .build();
    }

    private static Map<String, AttributeValue> needItem(int remaining) {
        return Map.of("id", AttributeValue.fromS("n1"), "org", AttributeValue.fromS("Shelter"),
                "city", AttributeValue.fromS("Jaipur"), "item", AttributeValue.fromS("Blankets"),
                "quantity", AttributeValue.fromN("50"), "remaining", AttributeValue.fromN("" + remaining),
                "delivered", AttributeValue.fromN("0"), "createdAt", AttributeValue.fromN("1"));
    }

    @Test
    void pledgeIsOneTransactionGuardedOnRemainingAndKey() {
        var store = storeAnswering(req -> TransactWriteItemsResponse.builder().build());

        var result = store.pledge("n1", "key-00000001", "Asha", 20, 5L);

        assertInstanceOf(PledgeResult.Created.class, result);
        var tx = (TransactWriteItemsRequest) calls.getFirst();
        assertEquals(2, tx.transactItems().size());
        var update = tx.transactItems().get(0).update();
        assertEquals("needs", update.tableName());
        assertEquals("SET remaining = remaining - :q", update.updateExpression());
        assertEquals("attribute_exists(id) AND remaining >= :q", update.conditionExpression());
        assertEquals("20", update.expressionAttributeValues().get(":q").n());
        var put = tx.transactItems().get(1).put();
        assertEquals("pledges", put.tableName());
        assertEquals("attribute_not_exists(pledgeId)", put.conditionExpression());
        assertEquals("PLEDGED", put.item().get("status").s());
    }

    @Test
    void failedRemainingCheckReportsWhatIsLeft() {
        var store = storeAnswering(req -> req instanceof GetItemRequest
                ? GetItemResponse.builder().item(needItem(7)).build()
                : cancelled("ConditionalCheckFailed", "None"));

        assertEquals(new PledgeResult.NotEnough(7), store.pledge("n1", "key-00000001", "Asha", 20, 5L));
    }

    @Test
    void failedRemainingCheckOnMissingNeedIsNoSuchNeed() {
        var store = storeAnswering(req -> req instanceof GetItemRequest
                ? GetItemResponse.builder().build()
                : cancelled("ConditionalCheckFailed", "None"));

        assertEquals(new PledgeResult.NoSuchNeed(), store.pledge("n1", "key-00000001", "Asha", 20, 5L));
    }

    @Test
    void existingKeyReplaysTheOriginalPledge() {
        Map<String, AttributeValue> original = Map.of("needId", AttributeValue.fromS("n1"),
                "pledgeId", AttributeValue.fromS("key-00000001"), "donor", AttributeValue.fromS("Asha"),
                "quantity", AttributeValue.fromN("20"), "status", AttributeValue.fromS("PICKED_UP"),
                "createdAt", AttributeValue.fromN("3"));
        var store = storeAnswering(req -> req instanceof GetItemRequest
                ? GetItemResponse.builder().item(original).build()
                : cancelled("None", "ConditionalCheckFailed"));

        var result = store.pledge("n1", "key-00000001", "Asha", 20, 5L);

        var replayed = assertInstanceOf(PledgeResult.Replayed.class, result);
        assertEquals(PledgeStatus.PICKED_UP, replayed.pledge().status());
    }

    @Test
    void transactionConflictIsRetriedUntilItGoesThrough() {
        var store = storeAnswering(req -> calls.size() < 3
                ? cancelled("TransactionConflict", "None")
                : TransactWriteItemsResponse.builder().build());

        assertInstanceOf(PledgeResult.Created.class, store.pledge("n1", "key-00000001", "Asha", 1, 5L));
        assertEquals(3, calls.size());
    }

    @Test
    void conflictThatNeverClearsIsNotSwallowed() {
        var store = storeAnswering(req -> cancelled("TransactionConflict", "None"));

        assertThrows(TransactionCanceledException.class, () -> store.pledge("n1", "key-00000001", "Asha", 1, 5L));
        assertEquals(8, calls.size());
    }

    @Test
    void conditionFailureIsNotRetried() {
        var store = storeAnswering(req -> req instanceof GetItemRequest
                ? GetItemResponse.builder().item(needItem(0)).build()
                : cancelled("ConditionalCheckFailed", "None"));

        assertEquals(new PledgeResult.NotEnough(0), store.pledge("n1", "key-00000001", "Asha", 1, 5L));
        assertEquals(2, calls.size()); // one transaction, one read of what is left
    }

    @Test
    void deliveringMovesStatusAndAddsToDeliveredTogether() {
        var store = storeAnswering(req -> TransactWriteItemsResponse.builder().build());
        var pledge = new Pledge("n1", "key-00000001", "Asha", 20, PledgeStatus.PICKED_UP, 3L);

        assertTrue(store.advance(pledge, PledgeStatus.PICKED_UP, PledgeStatus.DELIVERED));

        var tx = (TransactWriteItemsRequest) calls.getFirst();
        assertEquals("#s = :from", tx.transactItems().get(0).update().conditionExpression());
        assertEquals("PICKED_UP", tx.transactItems().get(0).update().expressionAttributeValues().get(":from").s());
        assertEquals("delivered", tx.transactItems().get(1).update().expressionAttributeNames().get("#a"));
    }

    @Test
    void cancellingReturnsItemsAndPickupTouchesOnlyThePledge() {
        var store = storeAnswering(req -> TransactWriteItemsResponse.builder().build());
        var pledge = new Pledge("n1", "key-00000001", "Asha", 20, PledgeStatus.PLEDGED, 3L);

        store.advance(pledge, PledgeStatus.PLEDGED, PledgeStatus.CANCELLED);
        store.advance(pledge, PledgeStatus.PLEDGED, PledgeStatus.PICKED_UP);

        var cancel = (TransactWriteItemsRequest) calls.get(0);
        assertEquals("remaining", cancel.transactItems().get(1).update().expressionAttributeNames().get("#a"));
        assertEquals(1, ((TransactWriteItemsRequest) calls.get(1)).transactItems().size());
    }

    @Test
    void advanceReturnsFalseWhenSomeoneMovedThePledgeFirst() {
        var store = storeAnswering(req -> cancelled("ConditionalCheckFailed"));
        var pledge = new Pledge("n1", "key-00000001", "Asha", 20, PledgeStatus.PLEDGED, 3L);

        assertFalse(store.advance(pledge, PledgeStatus.PLEDGED, PledgeStatus.PICKED_UP));
    }
}
