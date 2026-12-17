package app.warmdrive;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/** Lambda entry point for the API Gateway HTTP API. Routes come from the route key set in template.yaml. */
public final class ApiHandler implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DriveService service;

    /** Used by Lambda: built once per container, so it is reused across requests. */
    public ApiHandler() {
        this(new DriveService(
                new DynamoStore(
                        DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
                        System.getenv("NEEDS_TABLE"),
                        System.getenv("PLEDGES_TABLE")),
                Clock.systemUTC(),
                System.getenv("COORDINATOR_CODE")));
    }

    public ApiHandler(DriveService service) {
        this.service = service;
    }

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context context) {
        try {
            return route(event);
        } catch (ApiException e) {
            return json(e.status(), Map.of("error", e.getMessage()));
        } catch (RuntimeException e) {
            if (context != null) {
                context.getLogger().log("Unhandled error: " + e);
            }
            return json(500, Map.of("error", "Something went wrong, please try again"));
        }
    }

    private APIGatewayV2HTTPResponse route(APIGatewayV2HTTPEvent event) {
        Map<String, String> path = event.getPathParameters() == null ? Map.of() : event.getPathParameters();
        Map<String, String> headers = event.getHeaders() == null ? Map.of() : event.getHeaders();
        String code = headers.get("x-coordinator-code");
        return switch (event.getRouteKey()) {
            case "GET /needs" -> json(200, Map.of("needs", service.listNeeds().stream().map(ApiHandler::needJson).toList()));
            case "GET /needs/{needId}" -> {
                var view = service.getNeed(path.get("needId"));
                Map<String, Object> body = needJson(view.need());
                body.put("pledges", view.pledges().stream().map(ApiHandler::pledgeJson).toList());
                yield json(200, body);
            }
            case "POST /needs" -> {
                JsonNode body = body(event);
                yield json(201, needJson(service.createNeed(code, str(body, "org"), str(body, "city"),
                        str(body, "item"), integer(body, "quantity"))));
            }
            case "POST /needs/{needId}/pledges" -> {
                JsonNode body = body(event);
                PledgeResult result = service.pledge(path.get("needId"), headers.get("idempotency-key"),
                        str(body, "donor"), integer(body, "quantity"));
                yield switch (result) {
                    case PledgeResult.Created c -> json(201, pledgeJson(c.pledge()));
                    case PledgeResult.Replayed r -> json(200, pledgeJson(r.pledge()));
                    case PledgeResult.NotEnough n -> json(409, Map.of(
                            "error", "Only " + n.remaining() + " still needed", "remaining", n.remaining()));
                    case PledgeResult.NoSuchNeed x -> json(404, Map.of("error", "No such need"));
                };
            }
            case "POST /needs/{needId}/pledges/{pledgeId}/status" -> {
                JsonNode body = body(event);
                yield json(200, pledgeJson(service.advance(code, path.get("needId"), path.get("pledgeId"),
                        str(body, "status"))));
            }
            default -> json(404, Map.of("error", "Not found"));
        };
    }

    static Map<String, Object> needJson(Need need) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", need.id());
        m.put("org", need.org());
        m.put("city", need.city());
        m.put("item", need.item());
        m.put("quantity", need.quantity());
        m.put("pledged", need.pledged());
        m.put("remaining", need.remaining());
        m.put("delivered", need.delivered());
        m.put("createdAt", need.createdAt());
        return m;
    }

    static Map<String, Object> pledgeJson(Pledge pledge) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", pledge.id());
        m.put("needId", pledge.needId());
        m.put("donor", pledge.donor());
        m.put("quantity", pledge.quantity());
        m.put("status", pledge.status().name());
        m.put("createdAt", pledge.createdAt());
        return m;
    }

    private static JsonNode body(APIGatewayV2HTTPEvent event) {
        String raw = event.getBody();
        if (raw == null || raw.isBlank()) {
            throw new ApiException(400, "JSON body required");
        }
        if (event.getIsBase64Encoded()) {
            raw = new String(java.util.Base64.getDecoder().decode(raw), java.nio.charset.StandardCharsets.UTF_8);
        }
        try {
            JsonNode node = JSON.readTree(raw);
            if (node == null || !node.isObject()) {
                throw new ApiException(400, "JSON object required");
            }
            return node;
        } catch (java.io.IOException e) {
            throw new ApiException(400, "Invalid JSON");
        }
    }

    private static String str(JsonNode body, String field) {
        JsonNode v = body.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static Integer integer(JsonNode body, String field) {
        JsonNode v = body.get(field);
        return v != null && v.canConvertToInt() && v.isIntegralNumber() ? v.intValue() : null;
    }

    private static APIGatewayV2HTTPResponse json(int status, Object body) {
        try {
            return APIGatewayV2HTTPResponse.builder()
                    .withStatusCode(status)
                    .withHeaders(Map.of("content-type", "application/json"))
                    .withBody(JSON.writeValueAsString(body))
                    .build();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
