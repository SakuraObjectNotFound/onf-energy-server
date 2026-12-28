// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.profiles.active=integration","spring.datasource.url=jdbc:h2:mem:api;MODE=MySQL;DATABASE_TO_LOWER=TRUE"})
@AutoConfigureMockMvc
class ApiBoundaryTest {
    private static final String OP=UUID.randomUUID().toString(), READ=UUID.randomUUID().toString(),
            EDGE=UUID.randomUUID().toString(), INSPECT=UUID.randomUUID().toString();
    private static final String APP="https://app.onfenergy.invalid";
    private final String stations="/api/stations";
    @DynamicPropertySource
    static void accounts(DynamicPropertyRegistry r) {
        r.add("onfenergy.operator",()->OP);
        r.add("onfenergy.viewer",()->READ);
        r.add("onfenergy.ingest",()->EDGE);
        r.add("onfenergy.inspector",()->INSPECT);
    }
    @Autowired MockMvc mvc;
    MockHttpServletRequestBuilder call(MockHttpServletRequestBuilder builder,String token){
        return builder.header("X-ONF-Energy","1").header("Authorization","Bearer "+token).contentType("application/json");
    }

    @Test void authenticationAndOrigin() throws Exception {
        mvc.perform(call(get("/api/me").header("Accept-Encoding", "gzip"),INSPECT))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().doesNotExist("Content-Encoding"));
        mvc.perform(get("/api/me")).andExpect(status().isForbidden());
        mvc.perform(get("/api/me").header("X-ONF-Energy","1")).andExpect(status().isUnauthorized());
        mvc.perform(options("/api/me").header("Origin",APP)).andExpect(status().isNoContent())
                .andExpect(header().string("Access-Control-Allow-Origin",APP))
                .andExpect(header().string("Access-Control-Allow-Headers","Authorization,Content-Type,X-ONF-Energy"));
        mvc.perform(options("/api/me").header("Origin","https://example.org"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        mvc.perform(call(get("/api/me"),INSPECT)).andExpect(status().isOk()).andExpect(jsonPath("$.demo").value(false));
        mvc.perform(call(post(stations),READ)).andExpect(status().isForbidden());
        mvc.perform(call(get(stations),EDGE)).andExpect(status().isForbidden());
        mvc.perform(call(post(stations+"/1/market/2026-08-21/versions"),INSPECT)).andExpect(status().isForbidden());
    }

    @Test void rejectStationRatingsThatWouldBeRounded() throws Exception {
        mvc.perform(call(post(stations),OP).content("""
                {"name":"Precision","zone":"UTC","powerKw":50.1236,"capacityKwh":200}
                """)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("额定功率（kW）最多允许 3 位小数"));
        mvc.perform(call(post(stations),OP).content("""
                {"name":"Precision","zone":"UTC","powerKw":50,"capacityKwh":200.12300000000000001}
                """)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("额定容量（kWh）最多允许 3 位小数"));
    }

    @Test void stationAlertAckAndRecovery() throws Exception {
        String station=stations+"/1";
        mvc.perform(call(post(stations),OP).content("""
                {"name":"Local test","zone":"Asia/Shanghai","powerKw":50.1230,"capacityKwh":200.10000}
                """)).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.powerKw").value(50.123))
                .andExpect(jsonPath("$.capacityKwh").value(200.1));
        mvc.perform(call(post(station+"/devices"),OP).content("""
                {"name":"Example","code":"R1","kind":"ESS"}
                """)).andExpect(status().isOk());
        mvc.perform(call(get(stations+"/2/devices"),READ)).andExpect(status().isNotFound());
        long time=System.currentTimeMillis()-60000;
        for(int temp:new int[]{47,48,44}){
            send(station,++time,temp);
        }
        mvc.perform(call(get(station+"/incidents"),READ))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].recoveredMs").isEmpty());
        String ack=station+"/incidents/1/ack";
        mvc.perform(call(post(ack),READ)).andExpect(status().isForbidden());
        mvc.perform(call(post(ack),INSPECT).content("{\"note\":\"reviewed\"}")).andExpect(status().isOk());
        mvc.perform(call(post(ack),INSPECT).content("{\"note\":\"again\"}")).andExpect(status().isConflict());
        mvc.perform(call(get(station+"/incidents/1"),READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.deviceCode").value("R1"))
                .andExpect(jsonPath("$.rule").value("HIGH_TEMP"))
                .andExpect(jsonPath("$.openedMs").value(time-2))
                .andExpect(jsonPath("$.note").value("reviewed"));
        mvc.perform(call(get(station+"/incidents/99"),READ)).andExpect(status().isNotFound());
        mvc.perform(call(get(stations+"/2/incidents/1"),READ)).andExpect(status().isNotFound());
        mvc.perform(call(get(station+"/incidents/1"),EDGE)).andExpect(status().isForbidden());
        send(station, time-10, 30);
        mvc.perform(call(get(station+"/incidents"),INSPECT)).andExpect(jsonPath("$[0].recoveredMs").isEmpty());
        send(station, ++time, 40);
        send(station, ++time, 49);
        mvc.perform(call(get(station+"/incidents"),READ)).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].ackBy").value("inspector"))
                .andExpect(jsonPath("$[1].recoveredMs").isNumber());

        String batch = """
            [{"deviceCode":"R1","ts":%d,"temperatureC":26},
             {"deviceCode":"R1","ts":%d,"temperatureC":55},
             {"deviceCode":"R1","ts":%d,"temperatureC":26},
             {"deviceCode":"R1","ts":%d,"temperatureC":60}]
            """.formatted(time+3,time+2,time+1,time-20);
        for(int count:new int[]{4,0}) {
            mvc.perform(call(post(station+"/telemetry"),EDGE).content(batch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(count));
        }
        mvc.perform(call(get(station+"/incidents"),READ))
            .andExpect(jsonPath("$.length()").value(4))
            .andExpect(jsonPath("$[0].reading").value(55))
            .andExpect(jsonPath("$[0].historical").value(false))
            .andExpect(jsonPath("$[0].recoveredMs").value(time+3))
            .andExpect(jsonPath("$[3].historical").value(true))
            .andExpect(jsonPath("$[3].recoveredMs").isEmpty())
            .andExpect(jsonPath("$[3].detectedThroughMs").value(time))
            .andExpect(jsonPath("$[3].reading").value(60));
        mvc.perform(call(get(station+"/telemetry/latest"),READ))
            .andExpect(jsonPath("$[0].ts").value(time+3));
        String page=station+"/incidents/page?size=1";
        mvc.perform(call(get(page+"&filter=historical"),READ)).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.pending").value(3))
                .andExpect(jsonPath("$.active").value(0)).andExpect(jsonPath("$.items[0].reading").value(60));
        mvc.perform(call(get(page+"&filter=pending&page=2"),INSPECT))
                .andExpect(jsonPath("$.items[0].reading").value(49));
        mvc.perform(call(get(page+"&filter=pending&deviceCode=R1&fromMs="+time+"&toMs="+(time+2)),READ))
                .andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.maxId").value(4)).andExpect(jsonPath("$.latestId").value(4));
        mvc.perform(call(get(page+"&beforeId=3"),READ)).andExpect(status().isBadRequest());
        mvc.perform(call(get(page+"&toMs=1&fromMs=2"),READ)).andExpect(status().isBadRequest());
        mvc.perform(call(get(page+"&filter=unknown"),READ)).andExpect(status().isBadRequest());
        mvc.perform(call(get(page+"&page=0"),READ)).andExpect(status().isBadRequest());
        String changed=station+"/incidents/2/ack";
        mvc.perform(call(post(changed),OP).content("{\"note\":\"late\",\"expectedRecoveredMs\":0}"))
                .andExpect(status().isConflict());
        mvc.perform(call(post(changed),OP).content("{\"note\":\"checked\",\"expectedRecoveredMs\":"+(time+1)+"}"))
                .andExpect(status().isOk());
        // 上一条刚被确认，下一页仍须读到光标之后的记录。
        mvc.perform(call(get(page+"&page=2&filter=pending&maxId=4&beforeId=2&beforeMs="+time),READ))
                .andExpect(jsonPath("$.items[0].reading").value(60)).andExpect(jsonPath("$.hasMore").value(false));
        mvc.perform(call(get(page+"&maxId=2"),READ)).andExpect(jsonPath("$.latestId").value(4))
                .andExpect(jsonPath("$.maxId").value(2)).andExpect(jsonPath("$.items[0].id").value(2));
        String batchId=UUID.randomUUID().toString();
        String submit=station+"/telemetry?batchId="+batchId;
        String receipt=station+"/telemetry/receipts/"+batchId;
        mvc.perform(call(get(receipt),READ)).andExpect(status().isNotFound());
        mvc.perform(call(post(submit),EDGE).content(batch)).andExpect(status().isForbidden());
        mvc.perform(call(post(submit),OP).content(batch)).andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicates").value(4));
        mvc.perform(call(post(submit),OP).content(batch)).andExpect(status().isConflict());
        mvc.perform(call(get(receipt),READ)).andExpect(jsonPath("$.batchId").value(batchId))
                .andExpect(jsonPath("$.details[0].deviceCode").value("R1"))
                .andExpect(jsonPath("$.details[0].count").value(4))
                .andExpect(jsonPath("$.details[0].fromMs").value(time-20))
                .andExpect(jsonPath("$.details[0].toMs").value(time+3))
                .andExpect(jsonPath("$.devices[0]").value("R1")).andExpect(jsonPath("$.deviceCount").value(1))
                .andExpect(jsonPath("$.fromMs").value(time-20)).andExpect(jsonPath("$.toMs").value(time+3));
        mvc.perform(call(get(receipt.replace("/1/","/2/")),READ)).andExpect(status().isNotFound());
    }

    @Test void refuseJavaOnlyZone() throws Exception {
        mvc.perform(call(post(stations),OP).content("""
                {"name":"Unsupported","zone":"UTC+08:00","powerKw":50,"capacityKwh":200}
                """)).andExpect(status().isBadRequest());
    }

    private void send(String station,long ts,int temp) throws Exception{
        mvc.perform(call(post(station+"/telemetry"),EDGE)
                .content("[{\"deviceCode\":\"R1\",\"ts\":"+ts+",\"temperatureC\":"+temp+"}]"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(1));
    }
}
