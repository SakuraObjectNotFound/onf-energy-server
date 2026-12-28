// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Set;
import java.util.regex.Pattern;

/** 设备快照采用 Unix 毫秒。储能放电、电网购电为正。 */
public record Sample(String deviceCode, Long ts, Double powerKw, Double soc, Double temperatureC,
                     Double loadKw, Double pvKw, Double gridKw) {
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}");
    private static final Set<String> FIELDS = Set.of("deviceCode", "ts", "powerKw", "soc",
            "temperatureC", "loadKw", "pvKw", "gridKw");

    // 拒绝隐式转换，防止小数时间戳取整后撞键。
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static Sample parse(JsonNode node) {
        if (!node.isObject() || !node.path("deviceCode").isTextual()
                || !node.path("ts").isIntegralNumber() || !node.path("ts").canConvertToLong()) {
            throw new IllegalArgumentException("Expected deviceCode and integer ts");
        }
        node.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) throw new IllegalArgumentException("Unknown telemetry field");
        });
        return new Sample(node.get("deviceCode").textValue(), node.get("ts").longValue(),
                number(node.get("powerKw")), number(node.get("soc")), number(node.get("temperatureC")),
                number(node.get("loadKw")), number(node.get("pvKw")), number(node.get("gridKw")));
    }

    private static Double number(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isNumber()) throw new IllegalArgumentException("Expected numeric telemetry value");
        return value.doubleValue();
    }

    static boolean validCode(String code) {
        return code != null && CODE.matcher(code).matches();
    }

    static void checkCode(String code) {
        if (!validCode(code)) throw new IllegalArgumentException("deviceCode 须为 1 至 64 个字符，以字母或数字开头");
    }

    void validate(long earliest, long latest) {
        checkCode(deviceCode);
        if (ts == null || ts < earliest || ts > latest) throw new IllegalArgumentException("ts 须为 Unix 毫秒时间戳，最早为 365 天前，最多领先服务器 5 分钟");
        if (powerKw == null && soc == null && temperatureC == null && loadKw == null
                && pvKw == null && gridKw == null) throw new IllegalArgumentException("至少填写一项测量值");
        check("soc", soc, 0, 100);
        check("temperatureC", temperatureC, -100, 250);
        check("powerKw", powerKw, -10_000_000, 10_000_000);
        check("gridKw", gridKw, -10_000_000, 10_000_000);
        check("loadKw", loadKw, 0, 10_000_000);
        check("pvKw", pvKw, 0, 10_000_000);
    }

    private static void check(String field, Double value, double min, double max) {
        if (value != null && (!Double.isFinite(value) || value < min || value > max)) {
            throw new IllegalArgumentException(field + " 须为 " + (long) min + " 到 " + (long) max + " 之间的数值");
        }
    }
}
