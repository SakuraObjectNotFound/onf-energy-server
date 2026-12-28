// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.telemetry;

import java.util.List;

/** 按时间发布设备新增采样，排除重投。 */
public record SamplesAccepted(long tenantId, long stationId, long deviceId, Long previousLatest,
                              List<Sample> samples) {}
