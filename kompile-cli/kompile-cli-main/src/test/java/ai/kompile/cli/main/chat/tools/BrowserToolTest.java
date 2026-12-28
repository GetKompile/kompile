/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BrowserToolTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private static final class StubCdpClient implements BrowserTool.CdpClient {
        String targetsJson = "[]";
        String versionJson = "{\"Browser\":\"Chrome/131.0\"}";
        final List<String> httpGets = new ArrayList<>();
        final List<String> commandTargets = new ArrayList<>();

        @Override
        public String httpGet(String url) throws IOException {
            httpGets.add(url);
            if (url.endsWith("/json/version")) return versionJson;
            if (url.endsWith("/json")) return targetsJson;
            if (url.contains("/json/new?")) {
                return "{\"id\":\"NEW_TAB_99\",\"type\":\"page\",\"url\":\"https://example.com\"}";
            }
            if (url.contains("/json/activate/") || url.contains("/json/close/")) {
                return "Target ok";
            }
            throw new IOException("Unexpected URL: " + url);
        }

        @Override
        public JsonNode sendCommand(int port, String targetId, String method, JsonNode params) {
            commandTargets.add(targetId + ":" + method);
            ObjectNode resp = OM.createObjectNode();
            ObjectNode res = resp.putObject("result").putObject("result");
            res.put("value", "ok:" + targetId);
            return resp;
        }
    }

    @Test
    void skipsChromeExtensionAndDevtoolsPagesWhenSelectingTarget() throws Exception {
        StubCdpClient cdp = new StubCdpClient();
        cdp.targetsJson = """
                [
                  {"id":"EXT_OFFSCREEN","type":"page","title":"","url":"chrome-extension://ghbmnnjooekpmoecnnnilnnbdlolhkhi/offscreendocument.html"},
                  {"id":"DEVTOOLS_1","type":"page","title":"DevTools","url":"devtools://devtools/bundled/inspector.html"},
                  {"id":"NEW_TAB","type":"page","title":"New Tab","url":"chrome://new-tab-page/"},
                  {"id":"REAL_HOVER","type":"page","title":"Hover DNS","url":"https://www.hover.com/control_panel/domain/getkompile.com/dns"},
                  {"id":"REAL_DISCOURSE","type":"page","title":"Discourse Admin","url":"https://community.konduit.ai/admin"}
                ]
                """;
        BrowserTool tool = new BrowserTool(cdp);

        ObjectNode evalParams = OM.createObjectNode().put("action", "evaluate").put("expression", "location.href");
        ToolResult res = tool.execute(evalParams, null);
        assertFalse(res.isError(), res.getOutput());
        assertEquals("ok:REAL_HOVER", res.getOutput());
        assertEquals(List.of("REAL_HOVER:Runtime.evaluate"), cdp.commandTargets);

        ToolResult tabsRes = tool.execute(OM.createObjectNode().put("action", "tabs"), null);
        assertFalse(tabsRes.isError());
        assertFalse(tabsRes.getOutput().contains("EXT_OFFSCREEN"));
        assertFalse(tabsRes.getOutput().contains("DEVTOOLS_1"));
        assertTrue(tabsRes.getOutput().contains("REAL_HOVER"));
        assertTrue(tabsRes.getOutput().contains("REAL_DISCOURSE"));
    }

    @Test
    void switchTabActivatesAndPinsTargetAcrossSubsequentCalls() throws Exception {
        StubCdpClient cdp = new StubCdpClient();
        cdp.targetsJson = """
                [
                  {"id":"EXT_1","type":"page","title":"","url":"chrome-extension://abc/offscreendocument.html"},
                  {"id":"TAB_HOVER","type":"page","title":"Hover DNS","url":"https://www.hover.com/control_panel"},
                  {"id":"TAB_GITBOOK","type":"page","title":"GitBook DL4J","url":"https://app.gitbook.com/o/dl4j"}
                ]
                """;
        BrowserTool tool = new BrowserTool(cdp);

        ToolResult sw = tool.execute(OM.createObjectNode().put("action", "switch_tab").put("url", "gitbook"), null);
        assertFalse(sw.isError(), sw.getOutput());
        assertTrue(sw.getOutput().contains("TAB_GITBOOK"));
        assertTrue(cdp.httpGets.stream().anyMatch(u -> u.endsWith("/json/activate/TAB_GITBOOK")));

        ToolResult evalRes = tool.execute(OM.createObjectNode().put("action", "evaluate").put("expression", "1+1"), null);
        assertFalse(evalRes.isError());
        assertEquals("ok:TAB_GITBOOK", evalRes.getOutput());

        // Close pinned tab -> clears pin and falls back cleanly.
        ToolResult closeRes = tool.execute(OM.createObjectNode().put("action", "close_tab"), null);
        assertFalse(closeRes.isError());
        assertTrue(cdp.httpGets.stream().anyMatch(u -> u.endsWith("/json/close/TAB_GITBOOK")));
    }

    @Test
    void launchReturnsAlreadyConnectedWhenCdpIsReachable() throws Exception {
        StubCdpClient cdp = new StubCdpClient();
        BrowserTool tool = new BrowserTool(cdp);

        ToolResult res = tool.execute(OM.createObjectNode().put("action", "launch"), null);
        assertFalse(res.isError(), res.getOutput());
        assertEquals("browser: already connected", res.getTitle());
    }

    @Test
    void browserBinaryCandidatesCoverLinuxMacAndWindows() {
        List<String> mac = BrowserTool.browserBinaryCandidates("mac os x", Map.of());
        assertTrue(mac.stream().anyMatch(s -> s.contains("Google Chrome.app")));

        List<String> win = BrowserTool.browserBinaryCandidates("windows 11", Map.of(
                "PROGRAMFILES", "C:\\Program Files",
                "LOCALAPPDATA", "C:\\Users\\dev\\AppData\\Local"));
        assertTrue(win.stream().anyMatch(s -> s.endsWith("chrome.exe")));
        assertTrue(win.stream().anyMatch(s -> s.endsWith("msedge.exe")));

        List<String> linux = BrowserTool.browserBinaryCandidates("linux", Map.of());
        assertTrue(linux.contains("google-chrome"));
        assertTrue(linux.contains("chromium"));
    }
}
