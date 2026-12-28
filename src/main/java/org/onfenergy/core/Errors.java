// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.core;

import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class Errors {
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalid(IllegalArgumentException e) { return problem(400, e.getMessage()); }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<?> conflict(IllegalStateException e) { return problem(409, e.getMessage()); }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<?> duplicate() { return problem(409, "记录已存在，请检查编号或刷新后重试"); }

    private static ResponseEntity<?> problem(int code, String reason) {
        return ResponseEntity.status(code).body(Map.of("message", reason == null ? "请检查提交内容" : reason));
    }
}
