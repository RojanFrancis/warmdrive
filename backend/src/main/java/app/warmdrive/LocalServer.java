package app.warmdrive;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Runs the same handler on localhost with an in-memory store, for building the UI without AWS.
 * Not used in the Lambda deployment. Start with: mvn -q compile exec:java, or run main().
 */
public final class LocalServer {

    private record Route(String method, Pattern pattern, String routeKey, List<String> params) {
    }

    private static final List<Route> ROUTES = List.of(
            new Route("GET", Pattern.compile("/needs"), "GET /needs", List.of()),
            new Route("POST", Pattern.compile("/needs"), "POST /needs", List.of()),
            new Route("GET", Pattern.compile("/needs/([^/]+)"), "GET /needs/{needId}", List.of("needId")),
            new Route("POST", Pattern.compile("/needs/([^/]+)/pledges"), "POST /needs/{needId}/pledges",
                    List.of("needId")),
            new Route("POST", Pattern.compile("/needs/([^/]+)/pledges/([^/]+)/status"),
                    "POST /needs/{needId}/pledges/{pledgeId}/status", List.of("needId", "pledgeId")));

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8787"));
        String code = System.getenv().getOrDefault("COORDINATOR_CODE", "local-coordinator");
        DriveService service = new DriveService(new InMemoryStore(), Clock.systemUTC(), code);
        Seed.load(service, code);
        ApiHandler handler = new ApiHandler(service);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", exchange -> handle(handler, exchange));
        server.start();
        System.out.println("WarmDrive local API on http://127.0.0.1:" + port + " (coordinator code: " + code + ")");
    }

    private static void handle(ApiHandler handler, HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().add("Access-Control-Allow-Headers",
                "content-type,idempotency-key,x-coordinator-code");
        exchange.getResponseHeaders().add("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
        if ("OPTIONS".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }
        APIGatewayV2HTTPEvent event = new APIGatewayV2HTTPEvent();
        event.setRouteKey("NONE");
        String path = exchange.getRequestURI().getPath();
        for (Route route : ROUTES) {
            Matcher m = route.pattern().matcher(path);
            if (route.method().equals(exchange.getRequestMethod()) && m.matches()) {
                event.setRouteKey(route.routeKey());
                Map<String, String> params = new HashMap<>();
                for (int i = 0; i < route.params().size(); i++) {
                    params.put(route.params().get(i), m.group(i + 1));
                }
                event.setPathParameters(params);
                break;
            }
        }
        Map<String, String> headers = new HashMap<>();
        exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.getFirst()));
        event.setHeaders(headers);
        event.setBody(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

        var response = handler.handleRequest(event, null);
        byte[] out = response.getBody().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(response.getStatusCode(), out.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(out);
        }
    }
}
