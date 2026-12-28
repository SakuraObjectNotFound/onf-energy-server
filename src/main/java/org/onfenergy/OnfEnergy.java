// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class OnfEnergy {
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(OnfEnergy.class);
        app.setBanner((env, source, out) ->
                out.println("ONF Energy | object not found | objectnotfound6@gmail.com | MIT"));
        app.run(args);
    }
}
