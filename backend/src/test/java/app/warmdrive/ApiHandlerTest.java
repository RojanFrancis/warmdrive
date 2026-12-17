package app.warmdrive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class ApiHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CODE = "test-coordinator";

    private ApiHandler handler;
    private String needId;

    @BeforeEach
    void setUp() throws Exception {
        handler = new ApiHandler(new DriveService(new InMemoryStore(), Clock.systemUTC(), CODE));
        var created = call("POST /needs", Map.of(), Map.of("x-coordinator-code", CODE),
                "{\"org\":\"Shelter\",\"city\":\"Jaipur\",\"item\":\"Blankets\",\"quantity\":10}");
        assertEquals(201, created.getStatusCode());
        needId = JSON.readTree(created.getBody()).get("id").asText();
    }

    private APIGatewayV2HTTPResponse call(String route, Map<String, String> path, Map<String, String> headers,
            String body) {
        var event = new APIGatewayV2HTTPEvent();
        event.setRouteKey(route);
        event.setPathParameters(new HashMap<>(path));
        event.setHeaders(new HashMap<>(headers));
        event.setBody(body);
        return handler.handleRequest(event, null);
    }

    private APIGatewayV2HTTPResponse pledge(String key, int quantity) {
        return call("POST /needs/{needId}/pledges", Map.of("needId", needId), Map.of("idempotency-key", key),
                "{\"donor\":\"Asha\",\"quantity\":" + quantity + "}");
    }

    @Test
    void pledgeFlowStatusCodes() throws Exception {
        assertEquals(201, pledge("key-00000001", 6).getStatusCode());
        assertEquals(200, pledge("key-00000001", 6).getStatusCode());
        var tooMany = pledge("key-00000002", 6);
        assertEquals(409, tooMany.getStatusCode());
        assertEquals(4, JSON.readTree(tooMany.getBody()).get("remaining").asInt());

        JsonNode need = JSON.readTree(call("GET /needs/{needId}", Map.of("needId", needId), Map.of(), null).getBody());
        assertEquals(6, need.get("pledged").asInt());
        assertEquals(1, need.get("pledges").size());
    }

    @Test
    void statusChangeNeedsCoordinatorCode() throws Exception {
        String pledgeId = JSON.readTree(pledge("key-00000001", 2).getBody()).get("id").asText();
        Map<String, String> path = Map.of("needId", needId, "pledgeId", pledgeId);

        var noCode = call("POST /needs/{needId}/pledges/{pledgeId}/status", path, Map.of(), "{\"status\":\"PICKED_UP\"}");
        var withCode = call("POST /needs/{needId}/pledges/{pledgeId}/status", path,
                Map.of("x-coordinator-code", CODE), "{\"status\":\"PICKED_UP\"}");

        assertEquals(403, noCode.getStatusCode());
        assertEquals(200, withCode.getStatusCode());
        assertEquals("PICKED_UP", JSON.readTree(withCode.getBody()).get("status").asText());
    }

    @Test
    void badBodiesAreClientErrors() {
        assertEquals(400, call("POST /needs/{needId}/pledges", Map.of("needId", needId),
                Map.of("idempotency-key", "key-00000001"), "not json").getStatusCode());
        assertEquals(400, call("POST /needs/{needId}/pledges", Map.of("needId", needId),
                Map.of("idempotency-key", "key-00000001"), "{\"quantity\":\"5\"}").getStatusCode());
        assertEquals(400, call("POST /needs/{needId}/pledges", Map.of("needId", needId),
                Map.of("idempotency-key", "key-00000001"), "{\"quantity\":2.5}").getStatusCode());
        assertEquals(404, call("GET /nope", Map.of(), Map.of(), null).getStatusCode());
    }

    @Test
    void listShowsNeeds() throws Exception {
        var list = call("GET /needs", Map.of(), Map.of(), null);
        assertEquals(200, list.getStatusCode());
        assertTrue(JSON.readTree(list.getBody()).get("needs").size() >= 1);
    }
}
