// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.core;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 无状态鉴权，凭据不进入 Cookie 或 URL。 */
@Component
public class ApiFilter extends OncePerRequestFilter {
    private final boolean demo;
    private final long tenant;
    private final Map<String, String> roles = new LinkedHashMap<>();

    public ApiFilter(Environment env,
                     @Value("${onfenergy.tenant:1}") long tenant,
                     @Value("${onfenergy.operator:}") String operator,
                     @Value("${onfenergy.viewer:}") String viewer,
                     @Value("${onfenergy.inspector:}") String inspector,
                     @Value("${onfenergy.ingest:}") String ingest) {
        this.tenant = tenant;
        demo = env.matchesProfiles("demo") && !env.matchesProfiles("live");
        if (tenant < 1) throw new IllegalArgumentException("Invalid tenant");
        if (!demo) {
            register(operator, "operator");
            if (!viewer.isBlank()) register(viewer, "viewer");
            if (!inspector.isBlank()) register(inspector, "inspector");
            if (!ingest.isBlank()) register(ingest, "ingest");
        }
    }

    private void register(String token, String role) {
        if (!token.matches("[A-Za-z0-9_.~-]{32,160}") || roles.containsKey(token))
            throw new IllegalStateException("Distinct 32–160 character API credentials are required");
        roles.put(token, role);
    }

    private String match(String supplied) {
        if (supplied == null || !supplied.startsWith("Bearer ")) return null;
        byte[] token = supplied.substring(7).getBytes(StandardCharsets.UTF_8);
        String role = null;
        for (var e : roles.entrySet()) {
            if (MessageDigest.isEqual(e.getKey().getBytes(StandardCharsets.UTF_8), token)) role = e.getValue();
        }
        return role;
    }

    @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; object-src 'none'; frame-ancestors 'none'; base-uri 'none'");
        if (demo && (!Set.of("127.0.0.1","localhost","[::1]").contains(req.getServerName())
                || !java.net.InetAddress.getByName(req.getRemoteAddr()).isLoopbackAddress())) {
            res.sendError(403); return;
        }
        String path = req.getRequestURI();
        if (Set.of("/", "/index.html", "/sw.js", "/mobile/", "/mobile/index.html", "/mobile/sw.js").contains(path)) {
            res.setHeader("Cache-Control", "no-cache");
        }
        if (path.startsWith("/api/")) {
            res.setHeader("Cache-Control","no-store");
            if (!demo && "https://app.onfenergy.invalid".equals(req.getHeader("Origin"))) {
                res.addHeader("Vary","Origin");
                res.setHeader("Access-Control-Allow-Origin","https://app.onfenergy.invalid");
                res.setHeader("Access-Control-Allow-Methods","GET,POST");
                res.setHeader("Access-Control-Allow-Headers","Authorization,Content-Type,X-ONF-Energy");
                if ("OPTIONS".equals(req.getMethod())) { res.setStatus(204);return; }
            }
            if (!"1".equals(req.getHeader("X-ONF-Energy"))) { res.sendError(403); return; }
            String role = demo ? "operator" : match(req.getHeader("Authorization"));
            if (role == null) { res.sendError(401); return; }
            boolean upload = "POST".equals(req.getMethod()) && path.matches("/api/stations/[0-9]+/telemetry");
            boolean ack = "POST".equals(req.getMethod()) && path.matches("/api/stations/[0-9]+/incidents/[0-9]+/ack");
            if ("inspector".equals(role) && !"GET".equals(req.getMethod()) && !ack) { res.sendError(403);return; }
            if (("ingest".equals(role) && !upload) || ("viewer".equals(role) && !"GET".equals(req.getMethod()))) {
                res.sendError(403); return;
            }
            req.setAttribute("principal", new Access.Identity(tenant, demo ? "demo" : role, role, demo));
        }
        chain.doFilter(req, res);
    }
}
