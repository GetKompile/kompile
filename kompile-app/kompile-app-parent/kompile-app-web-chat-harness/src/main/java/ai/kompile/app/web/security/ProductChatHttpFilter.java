package ai.kompile.app.web.security;

import ai.kompile.app.services.agent.ProductChatSessionService;
import ai.kompile.cli.common.ProductChatPolicy;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Trusted-local boundary, NOT authentication. Generic APIs are absent in product mode. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public final class ProductChatHttpFilter extends OncePerRequestFilter {
    public static final String VALIDATED_TURN_ATTRIBUTE = "kompile.product-chat.validated-turn";
    private static final String BASE = "/api/agents/chat";
    private static final int BODY_LIMIT = 131_072;
    private static final int DOMAIN_BODY_LIMIT = 150_000;
    private static final int DECLARATIVE_DOMAIN_BODY_LIMIT = 4 * 1024 * 1024;
    private static final int AUTH_BODY_LIMIT = 16_384;
    private static final String UUID_SEGMENT = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final String DOMAIN = BASE + "/product/domain/" + UUID_SEGMENT;
    private static final String AUTH = BASE + "/auth";
    private static final String POSITIVE_ID = "[1-9][0-9]{0,15}";
    private static final String RUN = "harness-product-[0-9a-f]{32}";
    private static final String APPROVAL = BASE + "/product/content-approvals/[A-Za-z0-9][A-Za-z0-9_-]{0,127}";
    private static final String CHANNELS = "/api/channel-integrations";
    private static final String CHANNEL_CONNECTION = CHANNELS + "/connections/[a-z0-9][a-z0-9._-]{0,62}";
    private static final String CHANNEL_PAIRING = CHANNEL_CONNECTION + "/telegram/pairings/[A-Za-z0-9_-]{1,128}";
    private static final int CHANNEL_BODY_LIMIT = 65_536;
    private static final String LOCAL_MODELS = BASE + "/sources/local-models";
    private static final String PEERS_MODELS = BASE + "/sources/peers/models";
    private static final String JOB_ID = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}";
    private static final String ADAPTER_ID = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}";
    private static final Set<String> LOCAL_MODEL_QUERY_KEYS = Set.of("q", "ggufOnly", "limit", "repository", "revision", "modelId", "peer", "model", "plan", "autorun", "file", "v");
    private static final int LOCAL_MODELS_BODY_LIMIT = 65_536;
    private final ProductChatSessionService products;
    private final Environment environment;
    private final ObjectMapper mapper;

    public ProductChatHttpFilter(ProductChatSessionService products, Environment environment, ObjectMapper mapper) {
        this.products = products; this.environment = environment;
        this.mapper = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostConstruct
    public void verifyLoopbackBind() {
        if (products.enabled() && !loopback(environment.getProperty("server.address")))
            throw new IllegalStateException("Product chat requires an explicit loopback server.address binding");
    }

    @Override protected boolean shouldNotFilterAsyncDispatch() { return false; }
    @Override protected boolean shouldNotFilterErrorDispatch() { return false; }
    @Override protected void doFilterNestedErrorDispatch(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        doFilterInternal(request, response, chain);
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!products.enabled()) { chain.doFilter(request, response); return; }
        if (!safeAuthority(request) || !boundedHeaders(request)) { reject(response, 403, "Product chat is trusted-loopback only"); return; }
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Security-Policy", "default-src 'self'; connect-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; frame-src 'self'; frame-ancestors 'self'; object-src 'none'; base-uri 'none'; form-action 'none'");
        if (request.getDispatcherType() == DispatcherType.ERROR) {
            // Container error dispatch uses /error (and retains the original
            // method). Do not turn a real 409/410/503 into the closed-route 404,
            // or expose the generic error controller's exception details.
            Object status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
            int code = status instanceof Integer value && value >= 400 && value <= 599 ? value : 500;
            reject(response, code, "Product request could not be completed");
            return;
        }
        String path = request.getRequestURI();
        if (path.length() > 2048 || path.contains("%") || path.contains("\\") || path.contains(";") || path.contains("..") || path.contains("//")
                || request.getHeader("Upgrade") != null || !request.getContextPath().isEmpty()) {
            reject(response, 404, "Not available in product chat"); return;
        }
        if (!path.startsWith("/api/") && !path.equals("/api")) {
            // The product app's static browser bundle is allowed; non-API transports aren't.
            if (!request.getMethod().equals("GET") || path.startsWith("/ws") || path.startsWith("/sock")) {
                reject(response, 404, "Not available in product chat"); return;
            }
            chain.doFilter(request, response); return;
        }
        ProductChatPolicy policy = safePolicy();
        ProductChatPolicy.DomainProxy domainProxy = policy == null ? null : policy.domainProxy();
        if (policy != null && policy.channels() != null && approvedChannelRoute(request.getMethod(), path)) {
            filterChannelRequest(request, response, chain, path); return;
        }
        if (approvedLocalModelsRoute(request.getMethod(), path)) {
            filterLocalModelsRequest(request, response, chain); return;
        }
        if (!approvedRoute(request.getMethod(), path, domainProxy)) { reject(response, 404, "Not available in product chat"); return; }
        if (request.getQueryString() != null && request.getQueryString().length() > 2048) { reject(response, 413, "Query too large"); return; }
        String method = request.getMethod();
        boolean domainRead = "GET".equals(method) && approvedDomainRoute("GET", path, domainProxy);
        boolean domainStaticCommand = "POST".equals(method) && path.matches(DOMAIN + "/api/tactical-boards/" + POSITIVE_ID + "/commands");
        boolean domainMutation = Set.of("POST", "PUT", "PATCH").contains(method) && approvedDomainRoute(method, path, domainProxy);
        boolean domainDelete = "DELETE".equals(method) && approvedDomainRoute("DELETE", path, domainProxy);
        boolean domainDeclarativeMutation = domainMutation && !domainStaticCommand;
        Set<String> queryFields = path.equals(BASE + "/active-run") || path.equals(BASE + "/product/transcript")
                ? Set.of("sessionId", "workingDirectory")
                : path.equals(BASE + "/lease")
                ? Set.of("sessionId", "workingDirectory", "clientId")
                : path.startsWith(BASE + "/events/")
                ? Set.of("after", "clientId")
                : path.equals(AUTH + "/status")
                ? Set.of("refresh")
                : Set.of();
        // Domain GET queries are parsed from the raw query by the closed proxy controller.
        int maxDomainQuery = domainProxy != null ? 512 : 128;
        if (domainRead && request.getQueryString() != null && request.getQueryString().length() > maxDomainQuery) {
            reject(response, 400, "Invalid domain query"); return;
        }
        if (!domainRead && queryFields.isEmpty() && request.getQueryString() != null && !request.getQueryString().isEmpty()) {
            reject(response, 400, "Unexpected product query parameter"); return;
        }
        // Never ask the servlet to parse a POST form before the byte limit is enforced.
        if (!queryFields.isEmpty()) for (var parameter : request.getParameterMap().entrySet()) {
            if (!queryFields.contains(parameter.getKey()) || parameter.getValue().length != 1
                    || parameter.getValue()[0].length() > 2048) {
                reject(response, 400, "Unexpected product query parameter"); return;
            }
        }
        if (request.getDispatcherType() == DispatcherType.ASYNC) { chain.doFilter(request, response); return; }
        if (Set.of("POST", "PUT", "PATCH", "DELETE").contains(method)) {
            boolean authPost = method.equals("POST") && approvedAuthRoute("POST", path);
            boolean localModelSelectPost = method.equals("POST") && path.equals(BASE + "/product/local-model");
            boolean leasePost = method.equals("POST") && (path.equals(BASE + "/lease/acquire")
                    || path.equals(BASE + "/lease/transfer") || path.equals(BASE + "/lease/release"));
            boolean leaseBeaconRelease = method.equals("POST") && path.equals(BASE + "/lease/release");
            int limit = path.matches(APPROVAL) ? 512
                    : (authPost || localModelSelectPost || leasePost) ? AUTH_BODY_LIMIT
                    : domainDeclarativeMutation ? DECLARATIVE_DOMAIN_BODY_LIMIT
                    : domainMutation ? DOMAIN_BODY_LIMIT : BODY_LIMIT;
            if (request.getContentLengthLong() > limit) { reject(response, 413, "Product request too large"); return; }
            byte[] body = request.getInputStream().readNBytes(limit + 1);
            if (body.length > limit) { reject(response, 413, "Product request too large"); return; }
            if (domainDelete) {
                if (body.length != 0) { reject(response, 400, "Domain delete does not accept a body"); return; }
                chain.doFilter(new BodyRequest(request, body), response); return;
            }
            if (domainMutation || authPost || localModelSelectPost || leasePost || path.matches(APPROVAL) || path.equals(BASE + "/stream") || path.matches(BASE + "/control/" + RUN)) {
                boolean validContentType = jsonRequest(request) || (leaseBeaconRelease && plainTextUtf8Request(request));
                if (!validContentType) { reject(response, 415, "UTF-8 JSON required"); return; }
                // Forward domain bytes unchanged: only its destination owns command decoding.
                if (domainMutation) { chain.doFilter(new BodyRequest(request, body), response); return; }
                try {
                    JsonNode frame = mapper.readTree(body);
                    if (authPost || localModelSelectPost || leasePost) {
                        if (frame == null || !frame.isObject()) {
                            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Request must be a JSON object");
                        }
                    } else if (path.endsWith("/stream")) {
                        products.validateBody(frame);
                        request.setAttribute(VALIDATED_TURN_ATTRIBUTE, Boolean.TRUE);
                    }
                    else if (path.matches(APPROVAL)) ProductChatSessionService.validateApprovalBody(frame);
                    else if (frame == null || !frame.isObject() || frame.size() != 1 || !frame.path("action").asText().equals("cancel"))
                        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only turn cancellation is allowed");
                } catch (ResponseStatusException refused) { reject(response, refused.getStatusCode().value(), "Product request refused"); return; }
                catch (RuntimeException | IOException invalid) { reject(response, 400, "Invalid product request"); return; }
            } else if (body.length != 0) { reject(response, 400, "Product session controls do not accept a body"); return; }
            chain.doFilter(new BodyRequest(request, body), response); return;
        }
        chain.doFilter(request, response);
    }

    private ProductChatPolicy safePolicy() {
        try {
            return products.policy();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    static boolean approvedRoute(String method, String path) {
        return approvedRoute(method, path, null);
    }

    static boolean approvedRoute(String method, String path, ProductChatPolicy.DomainProxy domainProxy) {
        if (approvedDomainRoute(method, path, domainProxy)) return true;
        if (approvedAuthRoute(method, path)) return true;
        if (method.equals("GET")) return path.equals(BASE + "/product")
                || path.equals(BASE + "/product/connection") || path.equals(BASE + "/product/dashboard")
                || path.equals(BASE + "/product/transcript") || path.equals(BASE + "/product/content-approvals")
                || path.matches(BASE + "/product/assets/[A-Za-z0-9][A-Za-z0-9_.-]{0,63}(?:/[A-Za-z0-9][A-Za-z0-9_.-]{0,63}){0,7}")
                || path.equals(BASE + "/active-run") || path.matches(BASE + "/events/" + RUN)
                || path.equals(BASE + "/lease")
                || path.equals(BASE + "/health");
        if (method.equals("POST")) return path.equals(BASE + "/product/session") || path.equals(BASE + "/product/local-model")
                || path.equals(BASE + "/stream")
                || path.equals(BASE + "/lease/acquire") || path.equals(BASE + "/lease/transfer")
                || path.equals(BASE + "/lease/release")
                || path.matches(BASE + "/(?:cancel|control)/" + RUN) || path.matches(APPROVAL);
        return method.equals("DELETE") && path.equals(BASE + "/product/session");
    }

    /**
     * Local model runtime management (HuggingFace GGUF search/download, cached inventory,
     * local serving start/stop, KV/context config, adapters, diagnostics, and peer models).
     */
    static boolean approvedLocalModelsRoute(String method, String path) {
        return switch (method) {
            case "GET", "HEAD" -> path.equals(LOCAL_MODELS + "/status")
                    || path.equals(LOCAL_MODELS + "/list")
                    || path.equals(LOCAL_MODELS + "/search")
                    || path.equals(LOCAL_MODELS + "/inspect")
                    || path.equals(LOCAL_MODELS + "/downloads")
                    || path.matches(LOCAL_MODELS + "/downloads/" + JOB_ID + "/stream")
                    || path.equals(LOCAL_MODELS + "/starts")
                    || path.matches(LOCAL_MODELS + "/starts/" + JOB_ID + "/stream")
                    || path.equals(LOCAL_MODELS + "/config")
                    || path.equals(LOCAL_MODELS + "/adapters")
                    || path.equals(LOCAL_MODELS + "/diagnostics")
                    || path.equals(LOCAL_MODELS + "/web-runner/status")
                    || path.equals(LOCAL_MODELS + "/web-runner/diagnostics")
                    || path.equals(LOCAL_MODELS + "/web-runner/tls/status")
                    || path.equals(LOCAL_MODELS + "/web-runner/tls/ca.crt")
                    || path.equals(LOCAL_MODELS + "/web-runner/tls/kompile-root-ca.cer")
                    || path.equals(LOCAL_MODELS + "/web-runner/tls/kompile-ca.mobileconfig")
                    || path.equals(LOCAL_MODELS + "/web-runner/tls/install-ca.sh")
                    || path.equals(LOCAL_MODELS + "/web-runner/model")
                    || path.equals(LOCAL_MODELS + "/web-runner/companion")
                    || path.equals(LOCAL_MODELS + "/web-runner/prepare")
                    || path.matches(LOCAL_MODELS + "/web-runner/prepare/" + JOB_ID)
                    || path.matches(LOCAL_MODELS + "/web-runner/prepare/" + JOB_ID + "/stream")
                    || path.equals(LOCAL_MODELS + "/web-runner/app")
                    || path.equals(LOCAL_MODELS + "/web-runner/app/")
                    || path.equals(LOCAL_MODELS + "/web-runner/app/index.html")
                    || path.equals(LOCAL_MODELS + "/web-runner/app/sdx-web-host.js")
                    || path.equals(LOCAL_MODELS + "/web-runner/app/pkg/sdx_web_runtime.js")
                    || path.equals(LOCAL_MODELS + "/web-runner/app/pkg/sdx_web_runtime_bg.wasm")
                    || path.equals(PEERS_MODELS);
            case "POST" -> path.equals(LOCAL_MODELS + "/download")
                    || path.equals(LOCAL_MODELS + "/downloads")
                    || path.matches(LOCAL_MODELS + "/downloads/" + JOB_ID + "/cancel")
                    || path.equals(LOCAL_MODELS + "/start")
                    || path.equals(LOCAL_MODELS + "/starts")
                    || path.matches(LOCAL_MODELS + "/starts/" + JOB_ID + "/cancel")
                    || path.equals(LOCAL_MODELS + "/stop")
                    || path.equals(LOCAL_MODELS + "/stop-all")
                    || path.equals(LOCAL_MODELS + "/restart")
                    || path.equals(LOCAL_MODELS + "/remove")
                    || path.equals(LOCAL_MODELS + "/config")
                    || path.equals(LOCAL_MODELS + "/adapters")
                    || path.equals(LOCAL_MODELS + "/diagnostics")
                    || path.equals(LOCAL_MODELS + "/web-runner/package")
                    || path.equals(LOCAL_MODELS + "/web-runner/diagnostics")
                    || path.equals(LOCAL_MODELS + "/web-runner/prepare")
                    || path.matches(LOCAL_MODELS + "/web-runner/prepare/" + JOB_ID + "/cancel");
            case "DELETE" -> path.matches(LOCAL_MODELS + "/adapters/" + ADAPTER_ID);
            default -> false;
        };
    }

    private static void filterLocalModelsRequest(HttpServletRequest request, HttpServletResponse response,
                                                 FilterChain chain) throws ServletException, IOException {
        if (request.getDispatcherType() == DispatcherType.ASYNC) {
            chain.doFilter(request, response); return;
        }
        String query = request.getQueryString();
        if (query != null && query.length() > 2048) { reject(response, 413, "Query too large"); return; }
        if (query != null && !query.isEmpty()) {
            for (var parameter : request.getParameterMap().entrySet()) {
                if (!LOCAL_MODEL_QUERY_KEYS.contains(parameter.getKey()) || parameter.getValue().length != 1
                        || parameter.getValue()[0].length() > 512) {
                    reject(response, 400, "Unexpected local model query parameter"); return;
                }
            }
        }
        String method = request.getMethod();
        if (method.equals("GET") || method.equals("HEAD")) {
            chain.doFilter(request, response); return;
        }
        if (request.getContentLengthLong() > LOCAL_MODELS_BODY_LIMIT) {
            reject(response, 413, "Local model request too large"); return;
        }
        byte[] body = request.getInputStream().readNBytes(LOCAL_MODELS_BODY_LIMIT + 1);
        if (body.length > LOCAL_MODELS_BODY_LIMIT) {
            reject(response, 413, "Local model request too large"); return;
        }
        if (method.equals("DELETE") && body.length != 0) {
            reject(response, 400, "Adapter removal does not accept a body"); return;
        }
        if (body.length != 0 && !jsonRequest(request)) {
            reject(response, 415, "UTF-8 JSON required"); return;
        }
        chain.doFilter(new BodyRequest(request, body), response);
    }

    /**
     * The harness channel control plane (the Web Harness Channels page API), opened only when the
     * installed policy declares {@code channels}. Browser login-code minting and provider webhooks
     * stay closed: the product host is loopback-only and never receives inbound provider traffic.
     */
    static boolean approvedChannelRoute(String method, String path) {
        return switch (method) {
            case "GET" -> path.equals(CHANNELS + "/providers")
                    || path.matches(CHANNELS + "/providers/[a-z][a-z0-9_-]{0,31}/auth")
                    || path.equals(CHANNELS + "/engines") || path.equals(CHANNELS + "/sessions")
                    || path.equals(CHANNELS + "/connections") || path.matches(CHANNEL_CONNECTION)
                    || path.matches(CHANNEL_CONNECTION + "/telegram/(?:diagnostics|webhook)")
                    || path.matches(CHANNEL_PAIRING)
                    || path.equals("/api/kclaw/channels");
            case "POST" -> path.equals(CHANNELS + "/connections")
                    || path.matches(CHANNEL_CONNECTION + "/(?:enable|disable|test|deliver)")
                    || path.matches(CHANNEL_CONNECTION + "/telegram/pairings")
                    || path.matches(CHANNEL_PAIRING + "/approve");
            case "PUT" -> path.matches(CHANNEL_CONNECTION);
            case "DELETE" -> path.matches(CHANNEL_CONNECTION) || path.matches(CHANNEL_PAIRING)
                    || path.matches(CHANNEL_CONNECTION + "/telegram/webhook");
            default -> false;
        };
    }

    /** Bounded JSON pass-through; the harness channel controller owns authorization and validation. */
    private static void filterChannelRequest(HttpServletRequest request, HttpServletResponse response,
                                             FilterChain chain, String path) throws ServletException, IOException {
        String method = request.getMethod();
        String query = request.getQueryString();
        if (query != null && !query.isEmpty()
                && !(method.equals("DELETE") && path.endsWith("/telegram/webhook")
                        && query.matches("dropPendingUpdates=(?:true|false)"))) {
            reject(response, 400, "Unexpected channel query parameter"); return;
        }
        if (request.getDispatcherType() == DispatcherType.ASYNC || method.equals("GET")) {
            chain.doFilter(request, response); return;
        }
        if (request.getContentLengthLong() > CHANNEL_BODY_LIMIT) { reject(response, 413, "Channel request too large"); return; }
        byte[] body = request.getInputStream().readNBytes(CHANNEL_BODY_LIMIT + 1);
        if (body.length > CHANNEL_BODY_LIMIT) { reject(response, 413, "Channel request too large"); return; }
        if (method.equals("DELETE") && body.length != 0) { reject(response, 400, "Channel removal does not accept a body"); return; }
        if (body.length != 0 && !jsonRequest(request)) { reject(response, 415, "UTF-8 JSON required"); return; }
        chain.doFilter(new BodyRequest(request, body), response);
    }

    private static boolean approvedAuthRoute(String method, String path) {
        if (method.equals("GET")) {
            return path.equals(AUTH + "/status")
                    || path.equals(AUTH + "/diagnostics")
                    || path.matches(AUTH + "/login/" + UUID_SEGMENT);
        }
        if (method.equals("POST")) {
            return path.equals(AUTH + "/api-key")
                    || path.equals(AUTH + "/switch")
                    || path.equals(AUTH + "/logout")
                    || path.equals(AUTH + "/login/start")
                    || path.matches(AUTH + "/login/" + UUID_SEGMENT + "/(?:reply|cancel)");
        }
        return false;
    }

    private static boolean approvedDomainRoute(String method, String path, ProductChatPolicy.DomainProxy domainProxy) {
        if (method.equals("POST") && path.matches(DOMAIN + "/api/tactical-boards/" + POSITIVE_ID + "/commands")) {
            return true;
        }
        if (method.equals("GET") && (path.matches(DOMAIN + "/api/tactical-boards/" + POSITIVE_ID)
                || path.matches(DOMAIN + "/api/world-sim/" + POSITIVE_ID + "/(?:story-candidates|decision-workbench)"))) {
            return true;
        }
        if (domainProxy == null || domainProxy.routes() == null || domainProxy.routes().isEmpty()) {
            return false;
        }
        String domainPrefix = BASE + "/product/domain/";
        if (!path.startsWith(domainPrefix)) {
            return false;
        }
        String rest = path.substring(domainPrefix.length());
        int slash = rest.indexOf('/');
        if (slash != 36) {
            return false;
        }
        String runtimeId = rest.substring(0, slash);
        if (!runtimeId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            return false;
        }
        String subPath = rest.substring(slash);
        for (ProductChatPolicy.DomainRoute route : domainProxy.routes()) {
            if (route.methods() != null && route.methods().contains(method)
                    && matchesRouteTemplate(route.path(), subPath)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesRouteTemplate(String template, String actual) {
        if (template == null || actual == null) return false;
        String[] tParts = template.split("/", -1);
        String[] aParts = actual.split("/", -1);
        if (tParts.length != aParts.length) return false;
        for (int i = 0; i < tParts.length; i++) {
            String t = tParts[i];
            String a = aParts[i];
            if (t.startsWith("{") && t.endsWith("}")) {
                if (!a.matches("[A-Za-z0-9._-]{1,128}")) return false;
            } else if (!t.equals(a)) {
                return false;
            }
        }
        return true;
    }

    private static boolean jsonRequest(HttpServletRequest request) {
        if (request.getHeader("Content-Encoding") != null) return false;
        List<String> types = Collections.list(request.getHeaders("Content-Type"));
        if (types.size() != 1) return false;
        try {
            MediaType parsed = MediaType.parseMediaType(types.get(0));
            return parsed.getType().equals("application") && parsed.getSubtype().equals("json")
                    && parsed.getParameters().keySet().stream().allMatch("charset"::equalsIgnoreCase)
                    && (parsed.getCharset() == null || parsed.getCharset().equals(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException invalid) { return false; }
    }

    private static boolean plainTextUtf8Request(HttpServletRequest request) {
        if (request.getHeader("Content-Encoding") != null) return false;
        List<String> types = Collections.list(request.getHeaders("Content-Type"));
        if (types.size() != 1) return false;
        try {
            MediaType parsed = MediaType.parseMediaType(types.get(0));
            return parsed.getType().equals("text") && parsed.getSubtype().equals("plain")
                    && parsed.getParameters().keySet().stream().allMatch("charset"::equalsIgnoreCase)
                    && (parsed.getCharset() == null || parsed.getCharset().equals(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException invalid) { return false; }
    }

    static boolean loopback(String host) {
        return Set.of("127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1", "[0:0:0:0:0:0:0:1]").contains(host == null ? "" : host);
    }

    static boolean safeAuthority(HttpServletRequest request) {
        if (!loopback(request.getRemoteAddr()) || !loopback(request.getLocalAddr())) return false;
        for (String header : List.of("Forwarded", "X-Forwarded-Host", "X-Forwarded-For", "X-Forwarded-Proto"))
            if (request.getHeader(header) != null) return false;
        if (Collections.list(request.getHeaders("Host")).size() != 1
                || Collections.list(request.getHeaders("Origin")).size() > 1) return false;
        String host = request.getHeader("Host");
        if (host == null || !host.matches("(?:127\\.0\\.0\\.1|localhost|\\[::1\\]|\\[0:0:0:0:0:0:0:1\\])(?::[0-9]{1,5})?")) return false;
        try {
            URI authority = URI.create(request.getScheme() + "://" + host);
            if (port(authority) != request.getLocalPort()) return false;
            String site = request.getHeader("Sec-Fetch-Site");
            if (site != null && !Set.of("same-origin", "none").contains(site)) return false;
            String origin = request.getHeader("Origin");
            if (origin == null) return true;
            URI source = URI.create(origin);
            return source.getUserInfo() == null && source.getRawQuery() == null && source.getRawFragment() == null
                    && (source.getRawPath() == null || source.getRawPath().isEmpty())
                    && authority.getScheme().equals(source.getScheme())
                    && authority.getHost().equals(source.getHost()) && port(authority) == port(source);
        } catch (IllegalArgumentException invalid) { return false; }
    }
    private static int port(URI uri) { return uri.getPort() >= 0 ? uri.getPort() : uri.getScheme().equals("https") ? 443 : 80; }
    private static boolean boundedHeaders(HttpServletRequest request) {
        int count = 0, bytes = 0;
        for (Enumeration<String> names = request.getHeaderNames(); names.hasMoreElements();) {
            String name = names.nextElement(); if (++count > 64) return false;
            for (Enumeration<String> values = request.getHeaders(name); values.hasMoreElements();) {
                bytes += name.length() + values.nextElement().length(); if (bytes > 16_384) return false;
            }
        }
        return true;
    }
    private static void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status); response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + message + "\"}");
    }

    private static final class BodyRequest extends HttpServletRequestWrapper {
        private final byte[] bytes;
        BodyRequest(HttpServletRequest request, byte[] bytes) { super(request); this.bytes = bytes; }
        @Override public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(bytes);
            return new ServletInputStream() {
                @Override public int read() { return input.read(); }
                @Override public boolean isFinished() { return input.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
            };
        }
        @Override public BufferedReader getReader() { return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8)); }
        @Override public int getContentLength() { return bytes.length; }
        @Override public long getContentLengthLong() { return bytes.length; }
    }
}
