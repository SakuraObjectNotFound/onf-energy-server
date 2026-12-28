// SPDX-FileCopyrightText: 2026 object not found
// SPDX-License-Identifier: MIT

package org.onfenergy.demo;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.onfenergy.telemetry.Sample;
import org.onfenergy.telemetry.TelemetryService;

/** 固定的 15 分钟合成均值，仅用于演示库。 */
@Component
@Profile("demo & !live")
public class DemoDay implements ApplicationRunner {
    private final JdbcTemplate db;
    private final TelemetryService telemetry;
    private static final long START = LocalDate.of(2026,8,21).atStartOfDay(ZoneId.of("Asia/Shanghai"))
            .toInstant().toEpochMilli();

    public DemoDay(JdbcTemplate db, TelemetryService telemetry) {
        this.db=db;
        this.telemetry=telemetry;
    }

    @Override public void run(ApplicationArguments args) {
        if (db.queryForObject("select count(*) from station",Integer.class)!=0) return;
        create(1,"云汀光储示范站",1);
        create(2,"松湾工业园储能站",0.5);
    }

    private void create(long id, String name, double scale) {
        db.update("insert into station(id,tenant_id,name,zone,power_kw,capacity_kwh) values(?,1,?,'Asia/Shanghai',?,?)",
                id,name,1000*scale,2400*scale);
        device(id,"ESS-01","储能系统总表","ESS");
        device(id,"BMS-01","电池簇监测单元","BMS");
        device(id,"PV-01","屋顶光伏阵列","PV");
        device(id,"MTR-01","并网双向电表","METER");
        List<Sample> rows=new ArrayList<>();
        double dc=960*scale;
        for (int i=0;i<96;i++) {
            long ts=START+i*900_000L;
            double h=i/4.0;
            double solar=Math.max(0,Math.sin((h-6.0)*Math.PI/12.5));
            double pv=round(scale*1280*solar*(0.92+0.065*Math.sin(i*0.51)));
            double load=round(scale*(350+520*Math.pow(Math.sin((h-4)*Math.PI/24),2)
                    +35*Math.sin(i*0.57)+64*Math.cos(i*0.12)+(i==73?450:0)));
            double kw=(h>=2 && h<4 || h>=12 && h<14) ? -446 :
                    (h>=9 && h<11 || h>=18 && h<20) ? 402.515 : 0;
            kw*=scale;
            dc-=0.25*(kw>0 ? kw/0.95 : kw*0.95);
            double grid=Math.round((load-pv-kw)*10000.0)/10000.0;
            double soc=round(dc*100/(2400*scale));
            double temp=round(24+solar*6+Math.abs(kw)*0.009);
            rows.add(new Sample("ESS-01",ts,kw,soc,temp,load,pv,grid));
            rows.add(new Sample("PV-01",ts,null,null,null,null,pv,null));
            rows.add(new Sample("MTR-01",ts,null,null,null,null,null,grid));
            rows.add(new Sample("BMS-01",ts,null,soc, id==1 && i==95 ? 46.8 : temp,null,null,null));
        }
        telemetry.seed(1,id,rows);
        db.update("insert into activity(tenant_id,station_id,who,action_name,detail,ts) values(1,?,'demo','DEMO_DAY',?,?)",
                id,"2026-08-21 / 4 × 96",START+95*900_000L);
    }

    private void device(long station,String code,String name,String kind) {
        db.update("insert into device(tenant_id,station_id,code,name,kind) values(1,?,?,?,?)",station,code,name,kind);
    }

    private static double round(double x) { return Math.round(x*10)/10.0; }
}
