// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.core;

import org.springframework.boot.autoconfigure.condition.ConditionalOnResource;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
@ConditionalOnResource(resources="classpath:static/mobile/index.html")
class PatrolPage {
    @GetMapping("/mobile")
    String directory() { return "redirect:/mobile/"; }

    @GetMapping("/mobile/")
    String home() { return "forward:/mobile/index.html"; }
}
