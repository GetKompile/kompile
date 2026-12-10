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

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * SPA root forwarder for the slim chat harness webapp.
 */
@Controller
public class HarnessSpaForwardController {

    @GetMapping({"/chat", "/chat/"})
    public String redirectChatToSpa() {
        return "redirect:/#/chat";
    }

    @GetMapping({"/sources", "/sources/"})
    public String redirectSourcesToSpa() {
        return "redirect:/#/sources";
    }

    @GetMapping({"/processes", "/processes/"})
    public String redirectProcessesToSpa() {
        return "redirect:/#/processes";
    }

    @GetMapping({"/insights", "/insights/"})
    public String redirectInsightsToSpa() {
        return "redirect:/#/insights";
    }

    @GetMapping({"/storage", "/storage/"})
    public String redirectStorageToSpa() {
        return "redirect:/#/storage";
    }

    @GetMapping({"/settings", "/settings/"})
    public String redirectSettingsToSpa() {
        return "redirect:/#/settings";
    }

    @GetMapping({"/channels", "/channels/"})
    public String redirectChannelsToSpa() {
        return "redirect:/#/channels";
    }

    @GetMapping({"/integrations", "/integrations/"})
    public String redirectIntegrationsToSpa() {
        return "redirect:/#/integrations";
    }

    @GetMapping({"/single-chat", "/single-chat/"})
    public String redirectSingleChatToSpa() {
        return "redirect:/#/single-chat";
    }

    @GetMapping("/")
    public String forwardRootToIndexHtml() {
        return "forward:/index.html";
    }
}
