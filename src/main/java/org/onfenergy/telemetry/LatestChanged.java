// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

/** 最新时间推进时，在写入事务内为每台设备同步发布一次。 */
public record LatestChanged(long tenantId, long stationId, long deviceId, Sample sample) {}
