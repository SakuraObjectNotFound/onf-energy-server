// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.core;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;

/** 仅带内容哈希的 JS 和 CSS 使用预压缩文件。 */
@RestController
public class PublicAssets {
    private static final String FILE = "/assets/{file:[a-zA-Z0-9_.-]+-[a-zA-Z0-9_-]{8}\\.(?:js|css)}";

    @GetMapping({FILE, "/{mobile:mobile}" + FILE})
    public ResponseEntity<Resource> asset(@PathVariable String file,
            @PathVariable(required = false) String mobile, @RequestHeader HttpHeaders headers) {
        String path = (mobile == null ? "static/assets/" : "static/mobile/assets/") + file;
        var original = new ClassPathResource(path);
        if (!original.exists()) return ResponseEntity.notFound().build();
        var gzip = new ClassPathResource(path + ".gz");
        String encoding = negotiate(headers, gzip.exists());
        if (encoding == null) return ResponseEntity.status(406).varyBy(HttpHeaders.ACCEPT_ENCODING).build();
        var response = ResponseEntity.ok().varyBy(HttpHeaders.ACCEPT_ENCODING)
                .contentType(MediaType.parseMediaType(file.endsWith(".css") ? "text/css" : "text/javascript"))
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=31536000, immutable");
        if (encoding.equals("gzip")) return response.header(HttpHeaders.CONTENT_ENCODING, "gzip").body(gzip);
        return response.body(original);
    }

    static String negotiate(HttpHeaders headers, boolean compressed) {
        Double gzip = null, identity = null, wildcard = null;
        for (String field : headers.getValuesAsList(HttpHeaders.ACCEPT_ENCODING)) {
            String[] pair = field.toLowerCase(Locale.ROOT).split(";", 2);
            double q = 1;
            if (pair.length == 2) {
                String value = pair[1].trim();
                q = value.matches("q=(?:0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?)")
                        ? Double.parseDouble(value.substring(2)) : 0;
            }
            switch (pair[0].trim()) {
                case "gzip" -> gzip = q;
                case "*" -> wildcard = q;
                case "identity" -> identity = q;
            }
        }
        double weight = gzip != null ? gzip : wildcard == null ? 0 : wildcard;
        if (compressed && weight > 0 && (identity == null || weight >= identity)) return "gzip";
        boolean excluded = identity != null ? identity == 0 : wildcard != null && wildcard == 0;
        return excluded ? null : "identity";
    }
}
