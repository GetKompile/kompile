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

@Controller
public class KourierSpaForwardController {

    @GetMapping({"/inbox", "/inbox/"})
    public String redirectInbox() {
        return "redirect:/#/inbox";
    }

    @GetMapping({"/calendar", "/calendar/"})
    public String redirectCalendar() {
        return "redirect:/#/calendar";
    }

    @GetMapping({"/schedules", "/schedules/"})
    public String redirectSchedules() {
        return "redirect:/#/schedules";
    }

    @GetMapping("/")
    public String forwardRoot() {
        return "forward:/index.html";
    }
}
