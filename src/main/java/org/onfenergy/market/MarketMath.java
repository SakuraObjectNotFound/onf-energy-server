// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.market;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.onfenergy.core.Station;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static java.math.BigDecimal.ZERO;
import static java.math.BigDecimal.valueOf;

/** 仅用于模拟。电池向电网放电为正。 */
public final class MarketMath {
    private MarketMath() {}

    private static final BigDecimal QUARTER = new BigDecimal("0.25");
    private static final BigDecimal HUNDRED = valueOf(100);
    private static final BigDecimal MAX_PRICE = valueOf(1000);
    private static final int POINTS = 96;

    // 拒绝用字符串表示报价、时段和版本号。
    static final class DecimalInput extends JsonDeserializer<BigDecimal> {
        @Override public BigDecimal deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.currentToken().isNumeric()) return context.reportInputMismatch(BigDecimal.class, "Expected number");
            return parser.getDecimalValue();
        }
    }

    static final class IntegerInput extends JsonDeserializer<Integer> {
        @Override public Integer deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) return context.reportInputMismatch(Integer.class, "Expected integer");
            return parser.getIntValue();
        }
    }

    public record Battery(@JsonDeserialize(using = DecimalInput.class) BigDecimal initialSoc,
                          @JsonDeserialize(using = DecimalInput.class) BigDecimal minSoc,
                          @JsonDeserialize(using = DecimalInput.class) BigDecimal maxSoc,
                          @JsonDeserialize(using = DecimalInput.class) BigDecimal chargeEfficiency,
                          @JsonDeserialize(using = DecimalInput.class) BigDecimal dischargeEfficiency) {}
    public record Bid(@JsonDeserialize(using = IntegerInput.class) int slot,
                      @JsonDeserialize(using = DecimalInput.class) BigDecimal powerKw,
                      @JsonDeserialize(using = DecimalInput.class) BigDecimal price) {}
    public record Draft(@JsonDeserialize(using = IntegerInput.class) Integer baseVersion, Battery battery, List<Bid> bids) {}
    public record Point(int slot, BigDecimal powerKw, BigDecimal price, BigDecimal kwh,
                        BigDecimal endSoc, BigDecimal amount) {}
    public record Plan(String zone, BigDecimal powerKw, BigDecimal capacityKwh, Battery battery,
                       List<Point> points, BigDecimal chargeKwh, BigDecimal dischargeKwh,
                       BigDecimal amount) {}
    public record Meter(@JsonDeserialize(using = IntegerInput.class) int slot,
                        @JsonDeserialize(using = DecimalInput.class) BigDecimal actualKw,
                        @JsonDeserialize(using = DecimalInput.class) BigDecimal deviationPrice) {}
    /** 计量来源由操作员提供，旧账单或未指定时可为空。 */
    public record Origin(String kind, String deviceCode, boolean powerEdited, boolean priceEdited) {
        public Origin {
            if (kind == null || !List.of("DEVICE", "SIMULATION", "PASTE", "MANUAL").contains(kind)) {
                throw new IllegalArgumentException("计量来源无效");
            }
            if ("DEVICE".equals(kind) ? deviceCode == null || !deviceCode.matches("[A-Z0-9][A-Z0-9._:-]{0,63}")
                    : deviceCode != null) {
                throw new IllegalArgumentException("请核对计量来源的设备编码");
            }
        }
    }
    public record Readings(List<Meter> meters, Origin origin) {
        public Readings(List<Meter> meters) { this(meters, null); }
    }
    public record Line(int slot, BigDecimal actualKw, BigDecimal deviationPrice,
                       BigDecimal actualKwh, BigDecimal deviationKwh, BigDecimal adjustment,
                       BigDecimal amount) {}
    public record Settlement(List<Line> lines, BigDecimal deviationKwh, BigDecimal adjustment,
                             BigDecimal amount, Origin origin) {}

    static void checkDay(String zone, LocalDate day) {
        ZoneId id = ZoneId.of(zone);
        Duration duration = Duration.between(day.atStartOfDay(id), day.plusDays(1).atStartOfDay(id));
        if (!duration.equals(Duration.ofHours(24))) {
            throw new IllegalArgumentException("该站点当日不是 24 小时，不能套用 96 点模型");
        }
    }

    static Draft demo(Station station) {
        Battery battery = new Battery(valueOf(40), valueOf(10), valueOf(90), valueOf(95), valueOf(95));
        // 每天充电两次，每次两小时，最多充入容量的 38%。
        BigDecimal charge = valueOf(station.capacityKwh()).multiply(new BigDecimal("0.2"))
                .min(valueOf(station.powerKw())).setScale(3, RoundingMode.DOWN);
        BigDecimal discharge = charge.multiply(new BigDecimal("0.9025")).setScale(3, RoundingMode.DOWN);
        List<Bid> bids = new ArrayList<>(POINTS);
        for (int i = 0; i < POINTS; i++) {
            int hour = i / 4;
            boolean buy = hour == 2 || hour == 3 || hour == 12 || hour == 13;
            boolean sell = hour == 9 || hour == 10 || hour == 18 || hour == 19;
            bids.add(new Bid(i + 1, buy ? charge.negate() : sell ? discharge : ZERO,
                    valueOf(buy ? 28 : sell ? 95 : 56, 2)));
        }
        return new Draft(0, battery, List.copyOf(bids));
    }

    static Plan plan(Station station, Draft draft) {
        require96(draft.bids(), "申报");
        BigDecimal limit = valueOf(station.powerKw());
        BigDecimal capacity = valueOf(station.capacityKwh());
        if (limit.signum() <= 0 || capacity.signum() <= 0) {
            throw new IllegalArgumentException("站点额定功率和容量须大于零");
        }
        Battery b = draft.battery();
        if (b == null) throw new IllegalArgumentException("请提供电池约束");
        BigDecimal floor = percent(b.minSoc(), "SOC 下限");
        BigDecimal ceiling = percent(b.maxSoc(), "SOC 上限");
        BigDecimal initial = percent(b.initialSoc(), "初始 SOC");
        BigDecimal chargeEta = percent(b.chargeEfficiency(), "充电效率");
        BigDecimal dischargeEta = percent(b.dischargeEfficiency(), "放电效率");
        if (floor.compareTo(ceiling) >= 0 || initial.compareTo(floor) < 0 || initial.compareTo(ceiling) > 0) {
            throw new IllegalArgumentException("请保证 SOC 下限低于上限，初始值在区间内");
        }
        if (chargeEta.signum() == 0 || dischargeEta.signum() == 0) {
            throw new IllegalArgumentException("充放电效率须大于零");
        }
        // 按可用交流电量（储能量 × 放电效率）校验边界，避免除法舍入。

        BigDecimal availableCapacity = capacity.multiply(dischargeEta);
        BigDecimal min = availableCapacity.multiply(floor);
        BigDecimal max = availableCapacity.multiply(ceiling);
        BigDecimal available = availableCapacity.multiply(initial);
        BigDecimal charge = ZERO, discharge = ZERO, total = ZERO;
        List<Point> points = new ArrayList<>(POINTS);
        for (int i = 0; i < POINTS; i++) {
            int slot = i + 1;
            Bid bid = draft.bids().get(i);
            checkSlot(bid == null ? 0 : bid.slot(), slot);
            BigDecimal kw = checked(bid.powerKw(), limit, 3, "第 " + slot + " 段申报功率 (kW)");
            BigDecimal price = checked(bid.price(), MAX_PRICE, 4, "第 " + slot + " 段申报单价");
            BigDecimal kwh = kw.multiply(QUARTER);
            if (kwh.signum() < 0) {
                charge = charge.subtract(kwh);
                available = available.subtract(kwh.multiply(chargeEta).multiply(dischargeEta));
            } else {
                discharge = discharge.add(kwh);
                available = available.subtract(kwh);
            }
            if (available.compareTo(min) < 0 || available.compareTo(max) > 0) {
                throw new IllegalArgumentException("第 " + slot + " 段结束时 SOC 超出允许范围");
            }
            BigDecimal soc = available.multiply(HUNDRED).divide(availableCapacity, 4, RoundingMode.HALF_UP);
            BigDecimal amount = money(kwh, price);
            points.add(new Point(slot, kw, price, kwh, soc, amount));
            total = total.add(amount);
        }
        return new Plan(station.zone(), limit, capacity, b, List.copyOf(points), charge, discharge, total);
    }

    static Settlement settle(Plan plan, Readings data) {
        require96(data.meters(), "计量");
        List<Line> lines = new ArrayList<>(POINTS);
        BigDecimal net = ZERO, adjustment = ZERO;
        for (Point point : plan.points()) {
            int slot = point.slot();
            Meter meter = data.meters().get(slot - 1);
            checkSlot(meter == null ? 0 : meter.slot(), slot);
            BigDecimal kw = checked(meter.actualKw(), plan.powerKw(), 6, "第 " + slot + " 段实测功率 (kW)");
            Origin origin = data.origin();
            if (origin != null && "SIMULATION".equals(origin.kind()) && !origin.powerEdited()
                    && kw.compareTo(point.powerKw().multiply(valueOf(98, 2))) != 0) {
                throw new IllegalArgumentException("模拟计量与计划功率的 98% 不一致，请核对来源及修改状态");
            }
            BigDecimal price = checked(meter.deviationPrice(), MAX_PRICE, 4, "第 " + slot + " 段偏差单价");
            BigDecimal actualKwh = kw.multiply(QUARTER);
            BigDecimal deviation = actualKwh.subtract(point.kwh());
            BigDecimal delta = money(deviation, price);
            lines.add(new Line(slot, kw, price, actualKwh, deviation, delta, point.amount().add(delta)));
            net = net.add(deviation);
            adjustment = adjustment.add(delta);
        }
        return new Settlement(List.copyOf(lines), net, adjustment, plan.amount().add(adjustment), data.origin());
    }

    private static BigDecimal money(BigDecimal kwh, BigDecimal price) {
        return kwh.multiply(price).setScale(2, RoundingMode.HALF_UP);
    }

    private static void require96(List<?> values, String label) {
        if (values == null || values.size() != POINTS) {
            throw new IllegalArgumentException(label + "需提供完整的 96 点数据");
        }
    }

    private static void checkSlot(int actual, int expected) {
        if (actual != expected) throw new IllegalArgumentException("时段须从 1 到 96 顺序连续，第 " + expected + " 段有误");
    }

    private static BigDecimal percent(BigDecimal value, String name) {
        if (checked(value, HUNDRED, 3, name).signum() < 0) {
            throw new IllegalArgumentException(name + "不能为负");
        }
        return value.movePointLeft(2);
    }

    private static BigDecimal checked(BigDecimal value, BigDecimal limit, int digits, String name) {
        if (value == null || value.scale() < -18 || value.scale() > 18 || value.abs().compareTo(limit) > 0
                || value.stripTrailingZeros().scale() > digits) {
            throw new IllegalArgumentException(name + "的绝对值不能超过 " + limit + "，最多 " + digits + " 位小数");
        }
        return value.setScale(digits, RoundingMode.UNNECESSARY);
    }
}
