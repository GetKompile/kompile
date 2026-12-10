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
 * SPA route forwarder for the standalone Coding Tools companion app (:8084).
 */
@Controller
public class CodingToolsSpaForwardController {

    @GetMapping({"/reviews", "/reviews/"})
    public String redirectReviews() {
        return "redirect:/#/reviews";
    }

    @GetMapping({"/drafts", "/drafts/"})
    public String redirectDrafts() {
        return "redirect:/#/drafts";
    }

    @GetMapping({"/diffs", "/diffs/"})
    public String redirectDiffs() {
        return "redirect:/#/diffs";
    }

    @GetMapping({"/builds", "/builds/"})
    public String redirectBuilds() {
        return "redirect:/#/builds";
    }

    @GetMapping({"/scripts", "/scripts/"})
    public String redirectScripts() {
        return "redirect:/#/scripts";
    }

    @GetMapping({"/context", "/context/"})
    public String redirectContext() {
        return "redirect:/#/context";
    }

    @GetMapping({"/git", "/git/"})
    public String redirectGit() {
        return "redirect:/#/git";
    }

    @GetMapping({"/code", "/code/"})
    public String redirectCode() {
        return "redirect:/#/code";
    }

    @GetMapping("/")
    public String forwardRoot() {
        return "forward:/index.html";
    }
}
