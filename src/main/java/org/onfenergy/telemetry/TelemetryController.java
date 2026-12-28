// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/api/stations/{stationId}/telemetry")
class TelemetryController {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final TelemetryService service;

    TelemetryController(TelemetryService service) {
        this.service = service;
    }

    @PostMapping(consumes = {"application/json", "application/*+json"})
    TelemetryService.Receipt ingest(@PathVariable long stationId,
                                    @RequestParam(required=false) String batchId, InputStream body) {
        var samples = new ArrayList<Sample>();
        try (JsonParser parser = JSON.createParser(body)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalArgumentException("请提交 JSON 数组，整批未写入。");
            }
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (samples.size() == 500) throw new IllegalArgumentException("请提交 1 到 500 条遥测记录，整批未写入。");
                samples.add(readSample(parser, samples.size() + 1));
            }
            if (parser.nextToken() != null) throw new IllegalArgumentException("数组后有多余内容，整批未写入。");
        } catch (IOException e) {
            throw TelemetryService.invalid(samples.size() + 1, null, "JSON 格式有误");
        }
        return batchId==null ? service.ingest(stationId, samples) : service.ingestBatch(stationId, samples, batchId);
    }

    @GetMapping("/receipts/{batchId}")
    TelemetryService.BatchReceipt receipt(@PathVariable long stationId,@PathVariable String batchId) {
        return service.receipt(stationId,batchId);
    }

    // 逐字段读取已解码的名称，保留首值。读完本条再报错，兼容 deviceCode 写在末尾。
    private static Sample readSample(JsonParser parser, int row) throws IOException {
        if (!parser.hasToken(JsonToken.START_OBJECT)) {
            throw TelemetryService.invalid(row, null, "每条采样须为对象");
        }
        ObjectNode fields = JSON.createObjectNode();
        String duplicate = null;
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String key = parser.currentName();
            if (!parser.nextToken().isScalarValue()) {
                throw TelemetryService.invalid(row, fields.path("deviceCode").textValue(), "采样字段不能是对象或数组");
            }
            JsonNode value = parser.readValueAsTree();
            if (fields.has(key)) {
                if (duplicate == null) duplicate = key;
            } else {
                fields.set(key, value);
            }
        }
        String code = fields.path("deviceCode").textValue();
        if (duplicate != null) {
            String field = Sample.validCode(duplicate) ? " " + duplicate : "";
            throw TelemetryService.invalid(row, code, "字段" + field + " 重复，请仅保留一个值");
        }
        try {
            return Sample.parse(fields);
        } catch (IllegalArgumentException e) {
            throw TelemetryService.invalid(row, code, "请检查采样字段、数值与毫秒时间戳");
        }
    }

    @GetMapping("/latest")
    List<Sample> latest(@PathVariable long stationId) {
        return service.latest(stationId);
    }

    @GetMapping
    List<Sample> history(@PathVariable long stationId, @RequestParam String deviceCode,
                         @RequestParam(defaultValue = "0") long from,
                         @RequestParam(defaultValue = "4102444800000") long to,
                         @RequestParam(defaultValue = "96") int limit) {
        return service.history(stationId, deviceCode, from, to, limit);
    }
}
