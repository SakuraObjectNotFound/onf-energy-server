// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class Payload {
    // 存储格式独立于 HTTP 的命名与空值配置。
    private static final ObjectMapper JSON = new ObjectMapper();

    private Payload() {}

    static String write(Sample sample) {
        try {
            return JSON.writeValueAsString(sample);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot encode telemetry", e);
        }
    }

    static Sample read(String payload) {
        try {
            return JSON.readValue(payload, Sample.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid telemetry payload", e);
        }
    }

    static byte[] fingerprint(String payload) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
