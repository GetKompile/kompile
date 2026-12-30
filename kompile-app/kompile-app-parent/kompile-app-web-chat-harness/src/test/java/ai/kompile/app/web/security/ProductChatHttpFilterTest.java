package ai.kompile.app.web.security;

import ai.kompile.app.services.agent.ProductChatSessionService;
import ai.kompile.cli.common.ProductChatPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProductChatHttpFilterTest {
    private static final String DOMAIN = "/api/agents/chat/product/domain/12345678-1234-1234-1234-123456789abc";
    private static final String COMMAND = DOMAIN + "/api/tactical-boards/1/commands";
    private static final String RUN = "harness-product-" + "a".repeat(32);
    @Test void bootRegistersTheOncePerRequestFilterForErrorDispatch() {
        assertTrue(new FilterRegistrationBean<>(enabled()).determineDispatcherTypes().contains(DispatcherType.ERROR));
    }

    @Test void containerErrorDispatchKeepsTypedStatusWithoutGenericDetails() throws Exception {
        for (int status : new int[]{400, 409, 410, 503}) {
            MockHttpServletRequest request = local("POST", "/error");
            request.setDispatcherType(DispatcherType.ERROR);
            request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
            request.setAttribute(RequestDispatcher.ERROR_MESSAGE, "private-fixture-error");
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicBoolean genericErrorController = new AtomicBoolean();
            enabled().doFilter(request, response, (r, s) -> genericErrorController.set(true));
            assertEquals(status, response.getStatus());
            assertFalse(genericErrorController.get());
            assertFalse(response.getContentAsString().contains("private-fixture-error"));
            assertNotNull(response.getHeader("Content-Security-Policy"));
        }
    }

    @Test void invalidContainerErrorStatusCannotBecomeSuccess() throws Exception {
        for (Object status : new Object[]{null, 200, 700, "409"}) {
            MockHttpServletRequest request = local("POST", "/error");
            request.setDispatcherType(DispatcherType.ERROR);
            request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
            MockHttpServletResponse response = new MockHttpServletResponse();
            enabled().doFilter(request, response, (r, s) -> fail("Generic error controller must remain absent"));
            assertEquals(500, response.getStatus());
        }
    }

    @Test void nestedContainerErrorDispatchAlsoKeepsConflict() throws Exception {
        ProductChatHttpFilter filter = enabled();
        MockHttpServletRequest request = local("GET", "/api/agents/chat/product");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (r, s) -> {
            request.setRequestURI("/error"); request.setMethod("POST");
            request.setDispatcherType(DispatcherType.ERROR);
            request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 409);
            filter.doFilter(request, response, (ignored, result) -> fail("Nested error cannot reach generic controller"));
        });
        assertEquals(409, response.getStatus());
    }

    @Test void refusesWildcardBindAndDnsRebindingAuthorities() {
        ProductChatSessionService products = mock(ProductChatSessionService.class); when(products.enabled()).thenReturn(true);
        ProductChatHttpFilter filter = new ProductChatHttpFilter(products, new MockEnvironment(), new ObjectMapper());
        assertThrows(IllegalStateException.class, filter::verifyLoopbackBind);
        ProductChatHttpFilter bound = new ProductChatHttpFilter(products,
                new MockEnvironment().withProperty("server.address", "127.0.0.1"), new ObjectMapper());
        assertDoesNotThrow(bound::verifyLoopbackBind);
        MockHttpServletRequest request = local("GET", "/api/agents/chat/product");
        assertTrue(ProductChatHttpFilter.safeAuthority(request));
        request.addHeader("Origin", "http://127.0.0.1:8081"); assertTrue(ProductChatHttpFilter.safeAuthority(request));
        request.removeHeader("Origin"); request.addHeader("Origin", "https://evil.example");
        assertFalse(ProductChatHttpFilter.safeAuthority(request));
        request.removeHeader("Origin"); request.removeHeader("Host"); request.addHeader("Host", "rebind.example:8081");
        assertFalse(ProductChatHttpFilter.safeAuthority(request));
        request.removeHeader("Host"); request.addHeader("Host", "127.0.0.1:8082");
        assertFalse(ProductChatHttpFilter.safeAuthority(request));
        request.removeHeader("Host"); request.addHeader("Host", "127.0.0.1:8081"); request.addHeader("X-Forwarded-Host", "127.0.0.1:8081");
        assertFalse(ProductChatHttpFilter.safeAuthority(request));
    }

    @Test void genericConfigurationNativeAndUnknownDomainApisAreNotMounted() {
        assertTrue(ProductChatHttpFilter.approvedRoute("GET", "/api/agents/chat/product"));
        assertTrue(ProductChatHttpFilter.approvedRoute("POST", "/api/agents/chat/stream"));
        for (String path : new String[]{"/api/folders", "/api/projects", "/api/agents/chat/session/setup", "/api/agents/chat/compact",
                "/api/agents/native", "/api/chat/config", "/api/roles", "/api/agents/chat/capabilities",
                "/api/agents/chat/product/domain/http://169.254.169.254", "/api/agents/chat/product/domain/redirect",
                "/api/agents/chat/product/domain/tactical-board"}) {
            assertFalse(ProductChatHttpFilter.approvedRoute("GET", path), path);
            assertFalse(ProductChatHttpFilter.approvedRoute("POST", path), path);
        }
        assertFalse(ProductChatHttpFilter.approvedRoute("PUT", "/api/agents/chat/product/session"));
        assertFalse(ProductChatHttpFilter.approvedRoute("GET", "/api/agents/chat/product/assets/../secret"));
    }

    @Test void contentApprovalRoutesAreExactAndBodiesCannotSelectToolsOrWorkers() throws Exception {
        String base = "/api/agents/chat/product/content-approvals";
        assertTrue(ProductChatHttpFilter.approvedRoute("GET", base));
        assertTrue(ProductChatHttpFilter.approvedRoute("POST", base + "/pending-1"));
        for (String method : List.of("GET", "PUT", "DELETE", "PATCH"))
            assertFalse(ProductChatHttpFilter.approvedRoute(method, base + "/pending-1"));
        assertFalse(ProductChatHttpFilter.approvedRoute("POST", base));
        for (String id : List.of("../x", "a/b", "a%2Fb", "a.b", "a".repeat(129)))
            assertFalse(ProductChatHttpFilter.approvedRoute("POST", base + "/" + id));
        for (String body : List.of("{\"allow\":true}", "{\"allow\":false}", "{\"allow\":\"true\"}",
                "{\"allow\":true,\"tool\":\"crawl_documents\"}", "{\"allow\":true,\"generation\":\"foreign\"}",
                "{\"allow\":true,\"approved\":true}", "{\"allow\":true,\"allow\":false}", "{}", "null",
                "{\"allow\":true} {}", "x".repeat(513))) {
            MockHttpServletRequest request = local("POST", base + "/pending-1"); request.setContentType("application/json");
            request.setContent(body.getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse response = new MockHttpServletResponse(); AtomicBoolean reached = new AtomicBoolean();
            enabled().doFilter(request, response, (r, s) -> reached.set(true));
            boolean valid = body.equals("{\"allow\":true}") || body.equals("{\"allow\":false}");
            assertEquals(valid, reached.get(), body);
            if (!valid) assertEquals(body.length() > 512 ? 413 : 400, response.getStatus());
        }
        MockHttpServletRequest foreign = local("POST", base + "/pending-1"); foreign.addHeader("Origin", "https://foreign.invalid");
        foreign.setContentType("application/json"); foreign.setContent("{\"allow\":true}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        enabled().doFilter(foreign, response, (r, s) -> fail("Cross-origin approval must not reach controls"));
        assertEquals(403, response.getStatus());
    }

    @Test void fullFilterDeniesBeforeAnyGenericControllerAndBoundsBodies() throws Exception {
        ProductChatSessionService products = mock(ProductChatSessionService.class); when(products.enabled()).thenReturn(true);
        ProductChatHttpFilter filter = new ProductChatHttpFilter(products,
                new MockEnvironment().withProperty("server.address", "127.0.0.1"), new ObjectMapper());
        AtomicBoolean reached = new AtomicBoolean();
        MockHttpServletResponse denied = new MockHttpServletResponse();
        filter.doFilter(local("GET", "/api/folders"), denied, (r, s) -> reached.set(true));
        assertEquals(404, denied.getStatus()); assertFalse(reached.get());
        MockHttpServletResponse matrixPath = new MockHttpServletResponse();
        filter.doFilter(local("GET", "/api;ignored/folders"), matrixPath, (r, s) -> reached.set(true));
        assertEquals(404, matrixPath.getStatus()); assertFalse(reached.get());
        MockHttpServletRequest body = local("POST", "/api/agents/chat/stream");
        body.setContentType("application/json"); body.setContent(new byte[131_073]);
        MockHttpServletResponse tooLarge = new MockHttpServletResponse();
        filter.doFilter(body, tooLarge, (r, s) -> reached.set(true));
        assertEquals(413, tooLarge.getStatus()); assertFalse(reached.get());
        MockHttpServletRequest duplicate = local("POST", "/api/agents/chat/stream"); duplicate.setContentType("application/json");
        duplicate.setContent("{\"message\":\"safe\",\"message\":\"escape\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        MockHttpServletResponse invalid = new MockHttpServletResponse();
        filter.doFilter(duplicate, invalid, (r, s) -> reached.set(true));
        assertEquals(400, invalid.getStatus()); assertFalse(reached.get());
        MockHttpServletRequest controls = local("POST", "/api/agents/chat/control/" + RUN); controls.setContentType("application/json");
        controls.setContent("{\"action\":\"set_model\",\"model\":\"escape\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        MockHttpServletResponse refused = new MockHttpServletResponse();
        filter.doFilter(controls, refused, (r, s) -> reached.set(true));
        assertEquals(403, refused.getStatus()); assertFalse(reached.get());
    }

    @Test void onlyTheFourExactSdkRouteAndMethodPatternsAreEnabled() {
        for (String path : List.of(DOMAIN + "/api/tactical-boards/1",
                DOMAIN + "/api/world-sim/2/story-candidates", DOMAIN + "/api/world-sim/3/decision-workbench")) {
            assertTrue(ProductChatHttpFilter.approvedRoute("GET", path), path);
            for (String method : List.of("POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"))
                assertFalse(ProductChatHttpFilter.approvedRoute(method, path), method + path);
        }
        assertTrue(ProductChatHttpFilter.approvedRoute("POST", COMMAND));
        for (String method : List.of("GET", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"))
            assertFalse(ProductChatHttpFilter.approvedRoute(method, COMMAND), method);
        for (String path : List.of(DOMAIN, DOMAIN + "/api/tactical-boards", DOMAIN + "/api/tactical-boards/0",
                DOMAIN + "/api/tactical-boards/01", DOMAIN + "/api/tactical-boards/-1",
                DOMAIN + "/api/tactical-boards/10000000000000000", DOMAIN + "/api/tactical-boards/1/export",
                DOMAIN + "/api/world-sim/1", DOMAIN + "/api/world-sim/1/commands", COMMAND + "/extra",
                DOMAIN.replace("12345678", "ABCDEFAB") + "/api/tactical-boards/1",
                "/api/agents/chat/product/domain/not-a-runtime/api/tactical-boards/1")) {
            assertFalse(ProductChatHttpFilter.approvedRoute("GET", path), path);
            assertFalse(ProductChatHttpFilter.approvedRoute("POST", path), path);
        }
        assertTrue(ProductChatHttpFilter.approvedRoute("GET", "/api/agents/chat/events/" + RUN));
        assertTrue(ProductChatHttpFilter.approvedRoute("POST", "/api/agents/chat/cancel/" + RUN));
        assertFalse(ProductChatHttpFilter.approvedRoute("POST", "/api/agents/chat/cancel/harness-product-random-generation"));
    }

    @Test void transcriptGetCanReachOnlyTheFixedIdentityControllerWhileGenericHistoryStaysClosed() throws Exception {
        ProductChatHttpFilter filter = enabled(); AtomicBoolean reached = new AtomicBoolean();
        String path = "/api/agents/chat/product/transcript";
        MockHttpServletRequest request = local("GET", path);
        request.setQueryString("sessionId=server-owned&workingDirectory=/fixed");
        request.addParameter("sessionId", "server-owned"); request.addParameter("workingDirectory", "/fixed");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (r, s) -> reached.set(true));
        assertTrue(reached.get()); assertEquals(200, response.getStatus());
        assertNotNull(response.getHeader("Content-Security-Policy"));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        assertFalse(ProductChatHttpFilter.approvedRoute("POST", path));
        for (String other : List.of("/api/workspace/chat/history", "/api/folders/history", "/api/agents/chat/history",
                "/api/agents/chat/transcript", "/api/providers", "/api/agents", "/api/roles"))
            assertFalse(ProductChatHttpFilter.approvedRoute("GET", other), other);
        MockHttpServletRequest unexpected = local("GET", path);
        unexpected.setQueryString("sessionId=x&provider=escape"); unexpected.addParameter("sessionId", "x");
        unexpected.addParameter("provider", "escape");
        MockHttpServletResponse invalid = new MockHttpServletResponse(); reached.set(false);
        filter.doFilter(unexpected, invalid, (r, s) -> reached.set(true));
        assertEquals(400, invalid.getStatus()); assertFalse(reached.get());
        MockHttpServletRequest duplicate = local("GET", path);
        duplicate.setQueryString("sessionId=x&sessionId=y"); duplicate.addParameter("sessionId", "x", "y");
        MockHttpServletResponse duplicates = new MockHttpServletResponse();
        filter.doFilter(duplicate, duplicates, (r, s) -> reached.set(true));
        assertEquals(400, duplicates.getStatus()); assertFalse(reached.get());
    }

    @Test void domainCommandsPassBoundedRawUtf8BytesUnchangedInsteadOfUsingTheSessionBodyGuard() throws Exception {
        ProductChatSessionService products = mock(ProductChatSessionService.class); when(products.enabled()).thenReturn(true);
        ProductChatHttpFilter filter = new ProductChatHttpFilter(products,
                new MockEnvironment().withProperty("server.address", "127.0.0.1"), new ObjectMapper());
        byte[] json = "{ \"note\" : \"é\", \"command\" : \"hold\" }".getBytes(StandardCharsets.UTF_8);
        byte[] body = Arrays.copyOf(json, 150_000); Arrays.fill(body, json.length, body.length, (byte) ' ');
        MockHttpServletRequest request = local("POST", COMMAND);
        request.setContentType("application/json; charset=\"UTF-8\""); request.setContent(body);
        MockHttpServletResponse response = new MockHttpServletResponse(); AtomicBoolean reached = new AtomicBoolean();
        filter.doFilter(request, response, (r, s) -> {
            reached.set(true);
            assertEquals(150_000, r.getContentLengthLong());
            assertArrayEquals(body, r.getInputStream().readAllBytes());
        });
        assertEquals(200, response.getStatus()); assertTrue(reached.get());
        verify(products, never()).validateBody(any());
        assertNotNull(response.getHeader("Content-Security-Policy"));
    }

    @Test void domainPostBoundsUnknownLengthBodiesRejectsQueriesAndNeverOpensOtherDomainPaths() throws Exception {
        ProductChatHttpFilter filter = enabled(); AtomicBoolean reached = new AtomicBoolean();
        MockHttpServletRequest huge = new MockHttpServletRequest("POST", COMMAND) {
            @Override public long getContentLengthLong() { return -1; }
            @Override public int getContentLength() { return -1; }
        };
        makeLocal(huge); huge.setContentType("application/json"); huge.setContent(new byte[150_001]);
        MockHttpServletResponse tooLarge = new MockHttpServletResponse();
        filter.doFilter(huge, tooLarge, (r, s) -> reached.set(true));
        assertEquals(413, tooLarge.getStatus()); assertFalse(reached.get());
        MockHttpServletRequest query = local("POST", COMMAND); query.setContentType("application/json");
        query.setQueryString("campaignId=1"); query.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse refused = new MockHttpServletResponse();
        filter.doFilter(query, refused, (r, s) -> reached.set(true));
        assertEquals(400, refused.getStatus()); assertFalse(reached.get());
        MockHttpServletRequest wrongPath = local("POST", DOMAIN + "/api/anything");
        wrongPath.setContentType("application/json"); wrongPath.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse closed = new MockHttpServletResponse();
        filter.doFilter(wrongPath, closed, (r, s) -> reached.set(true));
        assertEquals(404, closed.getStatus()); assertFalse(reached.get());
    }

    @Test void exactDomainGetQueriesReachTheControllerForRawSdkValidation() throws Exception {
        ProductChatHttpFilter filter = enabled();
        for (String route : List.of(DOMAIN + "/api/tactical-boards/1?campaignId=2",
                DOMAIN + "/api/world-sim/1/story-candidates?campaignId=2&limit=24",
                DOMAIN + "/api/world-sim/1/decision-workbench?campaignId=2")) {
            String[] parts = route.split("\\?", 2);
            MockHttpServletRequest request = local("GET", parts[0]); request.setQueryString(parts[1]);
            AtomicBoolean reached = new AtomicBoolean(); MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, (r, s) -> {
                reached.set(true); assertEquals(parts[1], ((HttpServletRequest) r).getQueryString());
            });
            assertEquals(200, response.getStatus()); assertTrue(reached.get());
        }
    }

    @Test void jsonMediaTypesCannotUsePrefixSpoofingParametersOrContentEncoding() throws Exception {
        ProductChatHttpFilter filter = enabled();
        for (String path : List.of(COMMAND, "/api/agents/chat/stream")) {
            for (String type : List.of("application/json-evil", "application/json;bogus=1", "application/json;charset=UTF-16",
                    "application/json;charset=not-a-charset", "text/json", "application/*", "application/json; charset=\"unclosed")) {
                MockHttpServletRequest request = local("POST", path); request.setContentType("application/json");
                request.setContent("{}".getBytes(StandardCharsets.UTF_8));
                MockHttpServletResponse response = new MockHttpServletResponse(); AtomicBoolean reached = new AtomicBoolean();
                // Do not let MockHttpServletRequest parse malformed media types before the real guard.
                filter.doFilter(withContentTypes(request, List.of(type)), response, (r, s) -> reached.set(true));
                assertEquals(415, response.getStatus(), type); assertFalse(reached.get(), type);
            }
        }
        for (String header : List.of("Content-Type", "Content-Encoding")) {
            MockHttpServletRequest request = local("POST", COMMAND); request.setContentType("application/json");
            if (header.equals("Content-Encoding")) request.addHeader(header, "gzip");
            request.setContent("{}".getBytes(StandardCharsets.UTF_8));
            HttpServletRequest checked = header.equals("Content-Type")
                    ? withContentTypes(request, List.of("application/json", "application/json")) : request;
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(checked, response, (r, s) -> fail("Ambiguous/encoded body must not reach a controller"));
            assertEquals(415, response.getStatus());
        }
        MockHttpServletRequest session = local("POST", "/api/agents/chat/product/session");
        session.setContentType("application/json"); session.setContent("null".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse refused = new MockHttpServletResponse();
        filter.doFilter(session, refused, (r, s) -> fail("Session controls require an empty body"));
        assertEquals(400, refused.getStatus());
    }

    private static HttpServletRequest withContentTypes(HttpServletRequest request, List<String> types) {
        return new HttpServletRequestWrapper(request) {
            @Override public String getContentType() { return types.get(0); }
            @Override public Enumeration<String> getHeaders(String name) {
                return name.equalsIgnoreCase("Content-Type") ? Collections.enumeration(types) : super.getHeaders(name);
            }
        };
    }

    private static ProductChatHttpFilter enabled() {
        ProductChatSessionService products = mock(ProductChatSessionService.class); when(products.enabled()).thenReturn(true);
        return new ProductChatHttpFilter(products,
                new MockEnvironment().withProperty("server.address", "127.0.0.1"), new ObjectMapper());
    }

    @Test void browserProviderAuthRoutesPassWithBoundedJsonWhileUnknownAuthRoutesStayClosed() throws Exception {
        ProductChatHttpFilter filter = enabled();
        String flowId = "12345678-1234-1234-1234-123456789abc";

        for (String getPath : List.of("/api/agents/chat/auth/status", "/api/agents/chat/auth/diagnostics",
                "/api/agents/chat/auth/login/" + flowId)) {
            MockHttpServletRequest req = local("GET", getPath);
            AtomicBoolean reached = new AtomicBoolean();
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (r, s) -> reached.set(true));
            assertEquals(200, resp.getStatus(), getPath);
            assertTrue(reached.get(), getPath);
        }

        for (String postPath : List.of("/api/agents/chat/auth/api-key", "/api/agents/chat/auth/switch",
                "/api/agents/chat/auth/logout", "/api/agents/chat/auth/login/start",
                "/api/agents/chat/auth/login/" + flowId + "/reply",
                "/api/agents/chat/auth/login/" + flowId + "/cancel")) {
            MockHttpServletRequest req = local("POST", postPath);
            req.setContentType("application/json");
            req.setContent("{\"provider\":\"openai\"}".getBytes(StandardCharsets.UTF_8));
            AtomicBoolean reached = new AtomicBoolean();
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (r, s) -> reached.set(true));
            assertEquals(200, resp.getStatus(), postPath);
            assertTrue(reached.get(), postPath);
        }

        MockHttpServletRequest badFlow = local("GET", "/api/agents/chat/auth/login/not-a-uuid");
        MockHttpServletResponse badFlowResp = new MockHttpServletResponse();
        filter.doFilter(badFlow, badFlowResp, (r, s) -> fail("Malformed auth flowId must stay closed"));
        assertEquals(404, badFlowResp.getStatus());

        MockHttpServletRequest nonJson = local("POST", "/api/agents/chat/auth/api-key");
        nonJson.setContentType("text/plain");
        nonJson.setContent("secret".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse nonJsonResp = new MockHttpServletResponse();
        filter.doFilter(nonJson, nonJsonResp, (r, s) -> fail("Non-JSON auth POST must be rejected"));
        assertEquals(415, nonJsonResp.getStatus());
    }

    @Test void declarativeHexBoardRoutesDeclaredInPolicyPassWhileUndeclaredPathsStayClosed() throws Exception {
        ProductChatPolicy policy = mock(ProductChatPolicy.class);
        ProductChatPolicy.DomainProxy proxy = new ProductChatPolicy.DomainProxy(
                "X-Elthoria-Runtime-Id",
                "elthoria.play-connection.v1",
                List.of(
                        new ProductChatPolicy.DomainRoute("/api/hex-boards/{mapId}", Set.of("GET"), Set.of("campaignId")),
                        new ProductChatPolicy.DomainRoute("/api/hex-boards/{mapId}/commands", Set.of("POST"), Set.of())
                ));
        when(policy.domainProxy()).thenReturn(proxy);
        ProductChatSessionService products = mock(ProductChatSessionService.class);
        when(products.enabled()).thenReturn(true);
        when(products.policy()).thenReturn(policy);
        ProductChatHttpFilter filter = new ProductChatHttpFilter(products,
                new MockEnvironment().withProperty("server.address", "127.0.0.1"), new ObjectMapper());

        MockHttpServletRequest hexGet = local("GET", DOMAIN + "/api/hex-boards/11");
        hexGet.setQueryString("campaignId=7");
        AtomicBoolean getReached = new AtomicBoolean();
        MockHttpServletResponse getResp = new MockHttpServletResponse();
        filter.doFilter(hexGet, getResp, (r, s) -> getReached.set(true));
        assertEquals(200, getResp.getStatus());
        assertTrue(getReached.get());

        MockHttpServletRequest hexPost = local("POST", DOMAIN + "/api/hex-boards/11/commands");
        hexPost.setContentType("application/json");
        hexPost.setContent("{\"commandType\":\"set_terrain\"}".getBytes(StandardCharsets.UTF_8));
        AtomicBoolean postReached = new AtomicBoolean();
        MockHttpServletResponse postResp = new MockHttpServletResponse();
        filter.doFilter(hexPost, postResp, (r, s) -> postReached.set(true));
        assertEquals(200, postResp.getStatus());
        assertTrue(postReached.get());

        MockHttpServletRequest wrongMethod = local("DELETE", DOMAIN + "/api/hex-boards/11");
        AtomicBoolean delReached = new AtomicBoolean();
        MockHttpServletResponse delResp = new MockHttpServletResponse();
        filter.doFilter(wrongMethod, delResp, (r, s) -> delReached.set(true));
        assertEquals(404, delResp.getStatus());
        assertFalse(delReached.get());

        MockHttpServletRequest undeclared = local("GET", DOMAIN + "/api/undeclared-boards/11");
        AtomicBoolean unReached = new AtomicBoolean();
        MockHttpServletResponse unResp = new MockHttpServletResponse();
        filter.doFilter(undeclared, unResp, (r, s) -> unReached.set(true));
        assertEquals(404, unResp.getStatus());
        assertFalse(unReached.get());
    }

    @Test void harnessChannelManagementOpensOnlyWhenThePolicyDeclaresChannels() throws Exception {
        String conn = "/api/channel-integrations/connections/elthoria-table";
        ProductChatHttpFilter closed = enabled();
        MockHttpServletRequest closedList = local("GET", "/api/channel-integrations/connections");
        MockHttpServletResponse closedResp = new MockHttpServletResponse();
        closed.doFilter(closedList, closedResp, (r, s) -> fail("Channels must stay closed without the policy capability"));
        assertEquals(404, closedResp.getStatus());

        ProductChatPolicy policy = mock(ProductChatPolicy.class);
        when(policy.channels()).thenReturn(new ProductChatPolicy.ChannelsConfig("elthoria-discord-gm"));
        ProductChatSessionService products = mock(ProductChatSessionService.class);
        when(products.enabled()).thenReturn(true);
        when(products.policy()).thenReturn(policy);
        ProductChatHttpFilter filter = new ProductChatHttpFilter(products,
                new MockEnvironment().withProperty("server.address", "127.0.0.1"), new ObjectMapper());

        for (String[] route : new String[][] {
                {"GET", "/api/channel-integrations/providers"}, {"GET", "/api/channel-integrations/providers/discord/auth"},
                {"GET", "/api/channel-integrations/engines"}, {"GET", "/api/channel-integrations/sessions"},
                {"GET", "/api/channel-integrations/connections"}, {"GET", conn}, {"GET", "/api/kclaw/channels"},
                {"POST", conn + "/enable"}, {"POST", conn + "/disable"}, {"DELETE", conn}}) {
            MockHttpServletRequest req = local(route[0], route[1]);
            AtomicBoolean reached = new AtomicBoolean();
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (r, s) -> reached.set(true));
            assertEquals(200, resp.getStatus(), route[0] + " " + route[1]);
            assertTrue(reached.get(), route[0] + " " + route[1]);
        }

        for (String[] route : new String[][] {{"POST", "/api/channel-integrations/connections"}, {"PUT", conn},
                {"POST", conn + "/test"}}) {
            MockHttpServletRequest req = local(route[0], route[1]);
            req.setContentType("application/json");
            req.setContent("{\"name\":\"elthoria-table\",\"providerId\":\"discord\"}".getBytes(StandardCharsets.UTF_8));
            AtomicBoolean reached = new AtomicBoolean();
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (r, s) -> reached.set(true));
            assertEquals(200, resp.getStatus(), route[0] + " " + route[1]);
            assertTrue(reached.get(), route[0] + " " + route[1]);
        }

        MockHttpServletRequest plain = local("POST", "/api/channel-integrations/connections");
        plain.setContentType("text/plain");
        plain.setContent("token".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse plainResp = new MockHttpServletResponse();
        filter.doFilter(plain, plainResp, (r, s) -> fail("Non-JSON channel bodies must be rejected"));
        assertEquals(415, plainResp.getStatus());

        MockHttpServletRequest huge = local("POST", "/api/channel-integrations/connections");
        huge.setContentType("application/json");
        huge.setContent(new byte[65_537]);
        MockHttpServletResponse hugeResp = new MockHttpServletResponse();
        filter.doFilter(huge, hugeResp, (r, s) -> fail("Oversized channel bodies must be rejected"));
        assertEquals(413, hugeResp.getStatus());

        MockHttpServletRequest query = local("GET", "/api/channel-integrations/connections");
        query.setQueryString("debug=true");
        MockHttpServletResponse queryResp = new MockHttpServletResponse();
        filter.doFilter(query, queryResp, (r, s) -> fail("Unexpected channel queries must be rejected"));
        assertEquals(400, queryResp.getStatus());

        MockHttpServletRequest drop = local("DELETE", conn + "/telegram/webhook");
        drop.setQueryString("dropPendingUpdates=false");
        AtomicBoolean dropReached = new AtomicBoolean();
        MockHttpServletResponse dropResp = new MockHttpServletResponse();
        filter.doFilter(drop, dropResp, (r, s) -> dropReached.set(true));
        assertTrue(dropReached.get());

        for (String[] route : new String[][] {
                {"POST", "/api/channel-integrations/browser-sessions"},
                {"POST", "/api/channel-integrations/browser-sessions/exchange"},
                {"POST", "/api/kclaw/channels/webhook/whatsapp"}, {"GET", "/api/kclaw/tasks"},
                {"POST", conn + "/rotate"}, {"GET", "/api/channel-integrations/connections/Upper"},
                {"PATCH", conn}, {"GET", "/api/oauth/providers"}}) {
            MockHttpServletRequest req = local(route[0], route[1]);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (r, s) -> fail("Must stay closed: " + route[0] + " " + route[1]));
            assertEquals(404, resp.getStatus(), route[0] + " " + route[1]);
        }
    }

    @Test void localModelRuntimeRoutesPassWithBoundedQueriesAndJsonWhileUnrelatedSourcesStayClosed() throws Exception {
        ProductChatHttpFilter filter = enabled();

        for (String getPath : List.of(
                "/api/agents/chat/sources/local-models/status",
                "/api/agents/chat/sources/local-models/list",
                "/api/agents/chat/sources/local-models/search",
                "/api/agents/chat/sources/local-models/inspect",
                "/api/agents/chat/sources/local-models/downloads",
                "/api/agents/chat/sources/local-models/downloads/dl-1/stream",
                "/api/agents/chat/sources/local-models/starts",
                "/api/agents/chat/sources/local-models/starts/st-1/stream",
                "/api/agents/chat/sources/local-models/config",
                "/api/agents/chat/sources/local-models/adapters",
                "/api/agents/chat/sources/local-models/diagnostics",
                "/api/agents/chat/sources/local-models/web-runner/status",
                "/api/agents/chat/sources/local-models/web-runner/diagnostics",
                "/api/agents/chat/sources/local-models/web-runner/tls/status",
                "/api/agents/chat/sources/local-models/web-runner/tls/ca.crt",
                "/api/agents/chat/sources/local-models/web-runner/tls/kompile-root-ca.cer",
                "/api/agents/chat/sources/local-models/web-runner/tls/kompile-ca.mobileconfig",
                "/api/agents/chat/sources/local-models/web-runner/tls/install-ca.sh",
                "/api/agents/chat/sources/local-models/web-runner/model",
                "/api/agents/chat/sources/local-models/web-runner/companion",
                "/api/agents/chat/sources/local-models/web-runner/app/pkg/sdx_web_runtime.js",
                "/api/agents/chat/sources/local-models/web-runner/app/pkg/sdx_web_runtime_bg.wasm",
                "/api/agents/chat/sources/local-models/web-runner/prepare",
                "/api/agents/chat/sources/local-models/web-runner/prepare/webprep-1",
                "/api/agents/chat/sources/local-models/web-runner/prepare/webprep-1/stream",
                "/api/agents/chat/sources/peers/models")) {
            MockHttpServletRequest req = local("GET", getPath);
            if (getPath.endsWith("/search")) {
                req.setQueryString("q=qwen&ggufOnly=true&limit=10");
                req.addParameter("q", "qwen");
                req.addParameter("ggufOnly", "true");
                req.addParameter("limit", "10");
            } else if (getPath.endsWith("sdx_web_runtime.js") || getPath.endsWith("sdx_web_runtime_bg.wasm")) {
                req.setQueryString("v=1735460000");
                req.addParameter("v", "1735460000");
            } else if (getPath.endsWith("/web-runner/model")) {
                req.setQueryString("modelId=web/qwen.sdz");
                req.addParameter("modelId", "web/qwen.sdz");
            } else if (getPath.endsWith("/web-runner/companion")) {
                req.setQueryString("modelId=web/qwen.sdz&file=tokenizer.json");
                req.addParameter("modelId", "web/qwen.sdz");
                req.addParameter("file", "tokenizer.json");
            }
            AtomicBoolean reached = new AtomicBoolean();
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (r, s) -> reached.set(true));
            assertEquals(200, resp.getStatus(), getPath);
            assertTrue(reached.get(), getPath);
        }

        for (String postPath : List.of(
                "/api/agents/chat/product/local-model",
                "/api/agents/chat/sources/local-models/downloads",
                "/api/agents/chat/sources/local-models/starts",
                "/api/agents/chat/sources/local-models/stop",
                "/api/agents/chat/sources/local-models/stop-all",
                "/api/agents/chat/sources/local-models/config",
                "/api/agents/chat/sources/local-models/diagnostics",
                "/api/agents/chat/sources/local-models/web-runner/prepare",
                "/api/agents/chat/sources/local-models/web-runner/prepare/webprep-1/cancel")) {
            MockHttpServletRequest req = local("POST", postPath);
            req.setContentType("application/json");
            req.setContent("{\"modelId\":\"Qwen/Qwen2.5-7B-Instruct-GGUF\"}".getBytes(StandardCharsets.UTF_8));
            AtomicBoolean reached = new AtomicBoolean();
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (r, s) -> reached.set(true));
            assertEquals(200, resp.getStatus(), postPath);
            assertTrue(reached.get(), postPath);
        }

        MockHttpServletRequest badSource = local("GET", "/api/agents/chat/sources/peers");
        MockHttpServletResponse badSourceResp = new MockHttpServletResponse();
        filter.doFilter(badSource, badSourceResp, (r, s) -> fail("Unrelated sources endpoints must stay closed"));
        assertEquals(404, badSourceResp.getStatus());

        MockHttpServletRequest badQuery = local("GET", "/api/agents/chat/sources/local-models/search");
        badQuery.setQueryString("evil=1");
        badQuery.addParameter("evil", "1");
        MockHttpServletResponse badQueryResp = new MockHttpServletResponse();
        filter.doFilter(badQuery, badQueryResp, (r, s) -> fail("Unexpected local-model query params must be rejected"));
        assertEquals(400, badQueryResp.getStatus());
    }

    @Test void chatLeaseRoutesAndEventsClientIdAreAllowedInProductChat() throws Exception {
        ProductChatHttpFilter filter = enabled();

        MockHttpServletRequest events = local("GET", "/api/agents/chat/events/" + RUN);
        events.setQueryString("after=0&clientId=client-abc");
        events.addParameter("after", "0");
        events.addParameter("clientId", "client-abc");
        AtomicBoolean eventsReached = new AtomicBoolean();
        MockHttpServletResponse eventsResp = new MockHttpServletResponse();
        filter.doFilter(events, eventsResp, (r, s) -> eventsReached.set(true));
        assertEquals(200, eventsResp.getStatus());
        assertTrue(eventsReached.get());

        MockHttpServletRequest leaseGet = local("GET", "/api/agents/chat/lease");
        leaseGet.setQueryString("sessionId=s1&clientId=client-abc");
        leaseGet.addParameter("sessionId", "s1");
        leaseGet.addParameter("clientId", "client-abc");
        AtomicBoolean leaseGetReached = new AtomicBoolean();
        MockHttpServletResponse leaseGetResp = new MockHttpServletResponse();
        filter.doFilter(leaseGet, leaseGetResp, (r, s) -> leaseGetReached.set(true));
        assertEquals(200, leaseGetResp.getStatus());
        assertTrue(leaseGetReached.get());

        for (String leasePostPath : List.of("/api/agents/chat/lease/acquire", "/api/agents/chat/lease/transfer", "/api/agents/chat/lease/release")) {
            MockHttpServletRequest req = local("POST", leasePostPath);
            req.setContentType("application/json");
            req.setContent("{\"sessionId\":\"s1\",\"clientId\":\"client-abc\"}".getBytes(StandardCharsets.UTF_8));
            AtomicBoolean reached = new AtomicBoolean();
            MockHttpServletResponse resp = new MockHttpServletResponse();
            filter.doFilter(req, resp, (r, s) -> reached.set(true));
            assertEquals(200, resp.getStatus(), leasePostPath);
            assertTrue(reached.get(), leasePostPath);
        }

        MockHttpServletRequest beaconRelease = local("POST", "/api/agents/chat/lease/release");
        beaconRelease.setContentType("text/plain;charset=UTF-8");
        beaconRelease.setContent("{\"sessionId\":\"s1\",\"clientId\":\"client-abc\"}".getBytes(StandardCharsets.UTF_8));
        AtomicBoolean beaconReached = new AtomicBoolean();
        MockHttpServletResponse beaconResp = new MockHttpServletResponse();
        filter.doFilter(beaconRelease, beaconResp, (r, s) -> beaconReached.set(true));
        assertEquals(200, beaconResp.getStatus());
        assertTrue(beaconReached.get());
    }

    @Test void ordinaryProcessRemainsUnchangedWithoutProductProfile() throws Exception {
        ProductChatSessionService products = mock(ProductChatSessionService.class); when(products.enabled()).thenReturn(false);
        ProductChatHttpFilter filter = new ProductChatHttpFilter(products, new MockEnvironment(), new ObjectMapper());
        assertDoesNotThrow(filter::verifyLoopbackBind);
        AtomicBoolean reached = new AtomicBoolean(); MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST", "/api/chat/config"), response, (r, s) -> reached.set(true));
        assertTrue(reached.get()); assertNull(response.getHeader("Content-Security-Policy"));
    }

    private static MockHttpServletRequest local(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        makeLocal(request);
        return request;
    }

    private static void makeLocal(MockHttpServletRequest request) {
        request.setRemoteAddr("127.0.0.1"); request.setLocalAddr("127.0.0.1");
        request.setLocalPort(8081); request.setScheme("http"); request.addHeader("Host", "127.0.0.1:8081");
    }
}
