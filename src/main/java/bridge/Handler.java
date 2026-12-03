package bridge;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPEvent;
import com.amazonaws.services.lambda.runtime.events.APIGatewayV2HTTPResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * TMview Live Data Bridge - AWS Lambda handler (API Gateway HTTP API).
 *
 * GET /search?q=<term>&page=<n>   live TMview search via rotating proxy
 * GET /health                     egress IP seen through the same proxy path
 *
 * All configuration comes from environment variables. Nothing is cached:
 * every /search call makes one live request to TMview.
 */
public class Handler implements RequestHandler<APIGatewayV2HTTPEvent, APIGatewayV2HTTPResponse> {

    static {
        // Java disables Basic auth for HTTPS proxy tunnels by default; proxy
        // providers need it. Must be set before the first HttpClient is built.
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
        System.setProperty("jdk.http.auth.proxying.disabledSchemes", "");
    }

    static final ObjectMapper JSON = new ObjectMapper();

    // ---- config (env-driven; no secrets in code) ----
    static final String SEARCH_URL = env("TMVIEW_SEARCH_URL", "https://www.tmdn.org/tmview/api/search/results");
    static final String HOME_URL = env("TMVIEW_HOME_URL", "https://www.tmdn.org/tmview/");
    static final String DETAIL_URL = "https://www.tmdn.org/tmdsviewcdc/trademark/data/";
    static final String IP_ECHO_URL = env("IP_ECHO_URL", "https://api.ipify.org?format=json");
    static final int PAGE_SIZE = Integer.parseInt(env("PAGE_SIZE", "30"));
    static final int TIMEOUT_S = Integer.parseInt(env("HTTP_TIMEOUT", "20"));
    static final int MAX_ATTEMPTS = Integer.parseInt(env("MAX_ATTEMPTS", "3"));
    static final long POLITE_DELAY_MS = Long.parseLong(env("POLITE_DELAY_MS", "1000"));
    // Comma-separated proxy URLs: http://user:pass@host:port
    // "{session}" is replaced with a random id per request (new exit IP on most gateways).
    static final List<String> PROXY_URLS = Arrays.stream(env("PROXY_URLS", "").split(","))
            .map(String::trim).filter(s -> !s.isEmpty()).toList();

    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    static final String[] FIELDS = {"ST13", "tmName", "tmOffice", "applicationNumber",
            "applicationDate", "tradeMarkStatus", "niceClass", "applicantName"};

    static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? def : v;
    }

    static class UpstreamException extends Exception {
        UpstreamException(String m) { super(m); }
    }

    interface Job<T> { T run(HttpClient c) throws Exception; }

    // ---- proxy rotation ----

    /** New client per attempt: random proxy from the pool + fresh session id, own cookie jar. */
    static HttpClient newClient() throws UpstreamException {
        if (PROXY_URLS.isEmpty())
            throw new UpstreamException("No proxy configured (PROXY_URLS is empty); refusing to call TMview directly.");
        String raw = PROXY_URLS.get(ThreadLocalRandom.current().nextInt(PROXY_URLS.size()))
                .replace("{session}", UUID.randomUUID().toString().replace("-", "").substring(0, 10));
        URI u = URI.create(raw);
        HttpClient.Builder b = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(TIMEOUT_S))
                .cookieHandler(new CookieManager())
                .proxy(ProxySelector.of(new InetSocketAddress(u.getHost(), u.getPort())));
        String ui = u.getRawUserInfo();
        if (ui != null) {
            int i = ui.indexOf(':');
            String user = URLDecoder.decode(i < 0 ? ui : ui.substring(0, i), java.nio.charset.StandardCharsets.UTF_8);
            char[] pass = (i < 0 ? "" : URLDecoder.decode(ui.substring(i + 1), java.nio.charset.StandardCharsets.UTF_8)).toCharArray();
            b.authenticator(new Authenticator() {
                @Override protected PasswordAuthentication getPasswordAuthentication() {
                    return getRequestorType() == RequestorType.PROXY ? new PasswordAuthentication(user, pass) : null;
                }
            });
        }
        return b.build();
    }

    /** Run the job; on failure wait politely and retry on a NEW proxy/exit IP. */
    static <T> T withRotation(Job<T> job) throws UpstreamException {
        Exception last = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                if (attempt > 0) Thread.sleep(POLITE_DELAY_MS << (attempt - 1)); // 1s, 2s
                return job.run(newClient());
            } catch (Exception e) {
                last = e;
                if (PROXY_URLS.isEmpty()) break;
            }
        }
        throw new UpstreamException("failed after " + MAX_ATTEMPTS + " attempt(s): " + last);
    }

    // ---- upstream calls ----

    /** IP-echo through the SAME client/proxy as the TMview call. */
    static String egressIp(HttpClient c) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(IP_ECHO_URL))
                .timeout(Duration.ofSeconds(TIMEOUT_S)).header("Accept", "application/json").GET().build();
        HttpResponse<String> r = c.send(req, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new UpstreamException("IP echo returned HTTP " + r.statusCode());
        return JSON.readTree(r.body()).path("ip").asText(null);
    }

    static HttpResponse<String> postSearch(HttpClient c, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(SEARCH_URL + "?translate=true"))
                .timeout(Duration.ofSeconds(TIMEOUT_S))
                .header("User-Agent", UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Content-Type", "application/json")
                .header("Origin", "https://www.tmdn.org")
                .header("Referer", "https://www.tmdn.org/tmview/")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return c.send(req, HttpResponse.BodyHandlers.ofString());
    }

    static JsonNode tmviewSearch(HttpClient c, String q, int page) throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("page", String.valueOf(page));
        body.put("pageSize", String.valueOf(PAGE_SIZE));
        body.put("criteria", "C"); // "contains" basic search
        body.put("basicSearch", q);
        ArrayNode f = body.putArray("fields");
        for (String s : FIELDS) f.add(s);
        String payload = JSON.writeValueAsString(body);

        HttpResponse<String> r = postSearch(c, payload);
        if (r.statusCode() == 401 || r.statusCode() == 403) {
            // Session priming: load the app page once to collect cookies, then retry once.
            c.send(HttpRequest.newBuilder(URI.create(HOME_URL)).timeout(Duration.ofSeconds(TIMEOUT_S))
                    .header("User-Agent", UA).header("Accept", "text/html").GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            Thread.sleep(POLITE_DELAY_MS);
            r = postSearch(c, payload);
        }
        if (r.statusCode() == 429) throw new UpstreamException("TMview rate-limited us (429)");
        if (r.statusCode() != 200) throw new UpstreamException("TMview returned HTTP " + r.statusCode());
        try {
            return JSON.readTree(r.body());
        } catch (Exception e) {
            throw new UpstreamException("TMview returned non-JSON (likely a block/challenge page)");
        }
    }

    // ---- mapping to the brief's JSON shape ----

    static JsonNode first(JsonNode n, String... keys) {
        for (String k : keys) {
            JsonNode v = n.get(k);
            if (v != null && !v.isNull() && !(v.isTextual() && v.asText().isEmpty())) return v;
        }
        return null;
    }

    static String text(JsonNode v) {
        if (v == null) return null;
        if (v.isArray()) {
            List<String> parts = new ArrayList<>();
            v.forEach(x -> parts.add(x.asText()));
            return String.join("; ", parts);
        }
        return v.asText();
    }

    static ArrayNode classes(JsonNode v) {
        ArrayNode out = JSON.createArrayNode();
        if (v == null) return out;
        List<String> raw = new ArrayList<>();
        if (v.isArray()) v.forEach(x -> raw.add(x.asText()));
        else raw.addAll(Arrays.asList(v.asText().split(",")));
        for (String s : raw) {
            try { out.add(Integer.parseInt(s.trim())); } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    static ObjectNode normalise(JsonNode raw, String q, int page, String ip) {
        JsonNode rows = first(raw, "tradeMarks", "results", "items");
        ArrayNode results = JSON.createArrayNode();
        if (rows != null && rows.isArray()) {
            for (JsonNode t : rows) {
                String st13 = text(first(t, "ST13", "st13"));
                ObjectNode o = results.addObject();
                o.put("name", text(first(t, "tmName", "name")));
                o.put("office", text(first(t, "tmOffice", "office")));
                o.put("status", text(first(t, "tradeMarkStatus", "status")));
                o.put("application_number", text(first(t, "applicationNumber")));
                o.set("nice_classes", classes(first(t, "niceClass", "niceClasses")));
                o.put("applicant", text(first(t, "applicantName", "applicant")));
                o.put("application_date", text(first(t, "applicationDate")));
                o.put("st13", st13);
                o.put("source_url", st13 == null ? null : DETAIL_URL + st13);
            }
        }
        JsonNode total = first(raw, "totalResults", "total");
        ObjectNode out = JSON.createObjectNode();
        out.put("query", q);
        out.put("page", page);
        out.put("total_results", total == null ? results.size() : total.asLong());
        out.put("count", results.size());
        out.set("results", results);
        out.put("egress_ip", ip);
        out.put("fetched_live_at", Instant.now().toString());
        return out;
    }

    // ---- routing ----

    static APIGatewayV2HTTPResponse respond(int code, JsonNode body) {
        return APIGatewayV2HTTPResponse.builder().withStatusCode(code)
                .withHeaders(Map.of("Content-Type", "application/json", "Cache-Control", "no-store"))
                .withBody(body.toString()).build();
    }

    static JsonNode error(String msg) {
        return JSON.createObjectNode().put("error", msg);
    }

    @Override
    public APIGatewayV2HTTPResponse handleRequest(APIGatewayV2HTTPEvent event, Context ctx) {
        String path = event.getRawPath() == null ? "" : event.getRawPath().replaceAll("/+$", "");
        Map<String, String> qs = event.getQueryStringParameters() == null ? Map.of() : event.getQueryStringParameters();
        try {
            if (path.endsWith("/health")) {
                String ip = withRotation(Handler::egressIp);
                return respond(200, JSON.createObjectNode().put("status", "ok").put("egress_ip", ip));
            }
            if (path.endsWith("/search")) {
                String q = qs.getOrDefault("q", "").trim();
                if (q.isEmpty() || q.length() > 100) return respond(400, error("q is required (1-100 chars)"));
                int page;
                try {
                    page = Integer.parseInt(qs.getOrDefault("page", "1"));
                    if (page < 1 || page > 500) throw new NumberFormatException();
                } catch (NumberFormatException e) {
                    return respond(400, error("page must be an integer 1-500"));
                }
                final int p = page;
                return respond(200, withRotation(c -> {
                    String ip = egressIp(c); // same client => same proxy path as the search
                    return normalise(tmviewSearch(c, q, p), q, p, ip);
                }));
            }
            return respond(404, error("not found"));
        } catch (UpstreamException e) {
            return respond(502, JSON.createObjectNode().put("error", "upstream_failed").put("detail", e.getMessage()));
        }
    }

    /** Local smoke test: java -cp target/tmview-bridge.jar bridge.Handler nike 1 */
    public static void main(String[] a) {
        Handler h = new Handler();
        APIGatewayV2HTTPEvent e = new APIGatewayV2HTTPEvent();
        e.setRawPath("/health");
        System.out.println(h.handleRequest(e, null).getBody());
        e.setRawPath("/search");
        e.setQueryStringParameters(Map.of("q", a.length > 0 ? a[0] : "nike", "page", a.length > 1 ? a[1] : "1"));
        System.out.println(h.handleRequest(e, null).getBody());
    }
}
