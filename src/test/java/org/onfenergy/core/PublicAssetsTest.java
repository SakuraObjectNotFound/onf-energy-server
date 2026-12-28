// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.core;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import static org.assertj.core.api.Assertions.assertThat;

class PublicAssetsTest {
    private String choose(String value, boolean gzip) {
        var headers = new HttpHeaders();
        headers.set(HttpHeaders.ACCEPT_ENCODING, value);
        return PublicAssets.negotiate(headers, gzip);
    }

    @Test
    void negotiatesOnlyAvailableEncodingsAndHonorsExplicitExclusions() {
        assertThat(choose("br, GZip", true)).isEqualTo("gzip");
        assertThat(choose("gzip", false)).isEqualTo("identity");
        assertThat(choose("br, gzip;q=0, *;q=1", true)).isEqualTo("identity");
        assertThat(choose("identity;q=1, gzip;q=0.3", true)).isEqualTo("identity");
        assertThat(choose("gzip;q=0.1", true)).isEqualTo("gzip");
        assertThat(choose("gzip, identity;q=0", false)).isNull();
        assertThat(choose("*;q=0", true)).isNull();
        assertThat(choose("gzip;q=bad", true)).isEqualTo("identity");
    }
}
