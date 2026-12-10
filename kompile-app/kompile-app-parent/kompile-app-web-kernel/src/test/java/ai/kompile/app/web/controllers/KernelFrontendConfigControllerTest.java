/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.common.routing.WebHarnessLauncher;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KernelFrontendConfigControllerTest {

    @Test
    void surfacesLiveWebHarnessAndCompanionUrlsWhenRunning() {
        CompanionModuleDetector.Status status = mock(CompanionModuleDetector.Status.class);
        when(status.codingToolsInstalled()).thenReturn(true);
        when(status.codingToolsRunning()).thenReturn(true);
        when(status.activeCodingToolsUrl()).thenReturn("http://localhost:8084");
        when(status.crawlManagerInstalled()).thenReturn(false);
        when(status.crawlManagerRunning()).thenReturn(false);
        when(status.activeCrawlManagerUrl()).thenReturn(null);
        when(status.localRuntimeInstalled()).thenReturn(true);
        when(status.installedModules()).thenReturn(Map.of("coding-tools", true, "local-runtime", true));

        KernelFrontendConfigController controller = new KernelFrontendConfigController(
                () -> status,
                () -> "http://localhost:37151/");

        ResponseEntity<Map<String, Object>> resp = controller.getFrontendConfig();
        Map<String, Object> body = resp.getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("mode")).isEqualTo("contextual-intelligence");
        assertThat(body.get("chatHarnessInstalled")).isEqualTo(true);
        assertThat(body.get("chatRunning")).isEqualTo(true);
        assertThat(body.get("chatUrl")).isEqualTo("http://localhost:37151");
        assertThat(body.get("chatSettingsUrl")).isEqualTo("http://localhost:37151/#/settings");
        assertThat(body.get("chatSourcesUrl")).isEqualTo("http://localhost:37151/#/sources");
        assertThat(body.get("codingToolsRunning")).isEqualTo(true);
        assertThat(body.get("codingToolsUrl")).isEqualTo("http://localhost:8084");
    }

    @Test
    void handlesAbsentWebHarnessAndOnDemandLaunchCleanly() {
        KernelFrontendConfigController controller = new KernelFrontendConfigController(
                () -> null,
                () -> null,
                () -> true,
                () -> WebHarnessLauncher.LaunchResult.running("http://localhost:41234", true));

        Map<String, Object> body = controller.getFrontendConfig().getBody();
        assertThat(body).isNotNull();
        assertThat(body.get("chatHarnessInstalled")).isEqualTo(true);
        assertThat(body.get("chatRunning")).isEqualTo(false);
        assertThat(body.get("chatUrl")).isEqualTo("");

        ResponseEntity<Map<String, Object>> launch = controller.launchWebHarness();
        assertThat(launch.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(launch.getBody()).containsEntry("ok", true)
                .containsEntry("started", true)
                .containsEntry("chatUrl", "http://localhost:41234")
                .containsEntry("chatSettingsUrl", "http://localhost:41234/#/settings");

        KernelFrontendConfigController failing = new KernelFrontendConfigController(
                () -> null,
                () -> null,
                () -> false,
                () -> WebHarnessLauncher.LaunchResult.failure("Not installed"));
        ResponseEntity<Map<String, Object>> failedLaunch = failing.launchWebHarness();
        assertThat(failedLaunch.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(failedLaunch.getBody()).containsEntry("ok", false).containsEntry("error", "Not installed");
    }
}
