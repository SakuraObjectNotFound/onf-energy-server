<!--
  SPDX-FileCopyrightText: 2026 object not found
  SPDX-License-Identifier: MIT
-->

# ONF Energy Server · ONF 储能服务端

作者 **object not found** · [objectnotfound6@gmail.com](mailto:objectnotfound6@gmail.com) · [MIT](LICENSE)

ONF Energy Server 是用 Java 17 和 Spring Boot 编写的工商业储能服务端。网关上传设备快照，控制台和巡站应用共用同一套 API，查询历史、处理告警和核对交易账单。交易仅供模拟，不向设备下发指令，不对外报单或支付。

## 本地启动

以下命令从 `onf-energy-server` 目录执行。选一种方式即可。演示服务只在本机运行，默认具有写权限。两座虚构站点的数据存放在 H2 内存库，重启后还原。请勿将演示实例转发到公网。

### 直接体验控制台和巡站页

拿到第十轮完整审核包后，先解压，确保本目录与 `review-10` 同级。安装 Java 17，在 Windows PowerShell 中执行以下命令。

~~~powershell
java -version
..\review-10\Start-Review.ps1
~~~

看到 `Local demo ready` 后，打开[控制台](http://127.0.0.1:8760/)和[巡站页](http://127.0.0.1:8760/mobile/)。选「云汀光储示范站」，在巡站页确认 BMS-01 的高温告警，再刷新控制台。两端应显示已确认，告警仍未恢复。

结束时运行 `..\review-10\Stop-Review.ps1`。若 8760 已占用，启动和停止命令都加 `-Port 8860`，并替换访问地址中的端口。启动日志在 `../review-10/run/`。

### 从源码启动 API

安装 JDK 17 和 Maven 3.9，先用 `mvn -version` 核对 Java 版本。默认演示不需要安装 MySQL、TDengine 或前端依赖。

~~~sh
mvn -B clean verify
java -jar target/onf-energy-0.1.0-SNAPSHOT.jar
~~~

构建成功会显示 `BUILD SUCCESS`。启动时会打印 ONF Energy、作者、邮箱和 MIT 许可信息。服务默认监听 `127.0.0.1:8710`，可在启动前设置环境变量 `ONF_PORT`。独立构建只提供 API，访问根路径可能返回 404。

保留启动窗口，在另一个终端验证服务。Windows PowerShell 请把 `curl` 写成 `curl.exe`。

~~~sh
curl -H "X-ONF-Energy: 1" http://127.0.0.1:8710/api/me
curl -H "X-ONF-Energy: 1" http://127.0.0.1:8710/api/stations
curl -H "X-ONF-Energy: 1" "http://127.0.0.1:8710/api/stations/1/telemetry?deviceCode=ESS-01&limit=4"
~~~

首次启动时，三个请求应分别返回 `demo: true` 的身份、两座站点和 ESS-01 最后四条采样。回到启动窗口按 `Ctrl+C` 停止服务。

### 将前端一起打包

先停止旧 JAR。准备 Node.js 24 和 npm，将前端源码放在本仓库的同级目录。以下命令将两个前端的 `dist` 目录打入同一个 JAR。

~~~sh
cd ../onf-energy-console
npm ci
npm run build
cd ../onf-energy-app
npm ci
npm run build
cd ../onf-energy-server
mvn clean package "-Pconsole,patrol"
java -jar target/onf-energy-0.1.0-SNAPSHOT.jar
~~~

打开[控制台](http://127.0.0.1:8710/)和[巡站页](http://127.0.0.1:8710/mobile/)。只需要控制台时跳过 `onf-energy-app` 的构建，回到本仓库执行 `mvn clean package -Pconsole` 后启动 JAR。

## 代码入口

[启动类](src/main/java/org/onfenergy/OnfEnergy.java) 启动 Spring Boot 和定时任务。[DemoDay](src/main/java/org/onfenergy/demo/DemoDay.java) 只在启用 `demo` 且未启用 `live` 时初始化样例。

| 功能 | 从哪里看 |
|---|---|
| 站点、设备与身份 | [core](src/main/java/org/onfenergy/core) 中的 `ApiFilter` 校验请求，`Access` 从已验证的身份取得租户，`PlantApi` 管理台账和操作记录 |
| 上报与查询 | [telemetry](src/main/java/org/onfenergy/telemetry) 中的 `TelemetryService` 校验、去重、保存快照，`TelemetryArchive` 投递和合并查询历史 |
| 告警 | [Incidents](src/main/java/org/onfenergy/operations/Incidents.java) 在采集事务中逐点评估 `SamplesAccepted` 事件，单独记录人工确认 |
| 交易 | [market](src/main/java/org/onfenergy/market) 中的 `MarketController` 管理草稿、确认和账单，`MarketMath` 计算分段电量、SOC 和金额 |
| 测试与迁移 | [自动化测试](src/test/java/org/onfenergy) 随 `mvn verify` 执行。数据库变更在 [Flyway 目录](src/main/resources/db/migration) 新增版本，保留原脚本、历史计划及金额计算口径 |

## API 速查

所有 API 请求都要带 `X-ONF-Energy: 1`。提交 JSON 时设置 `Content-Type: application/json`。成功返回 JSON 或空响应。先用 `GET /api/me` 查看身份和演示标志，用 `GET /api/stations` 获取站点 ID。

创建站点用 `POST /api/stations`，提交 `name`、`zone`、`powerKw` 和 `capacityKwh`。时区填 `Asia/Shanghai` 等 IANA 地区时区或 `UTC`。功率和容量范围均为 0.001 至 100,000,000，最多三位小数，末尾的零不计。

**下表路径均需加上 `/api/stations/{stationId}` 前缀。** 例如首站设备列表为 `GET /api/stations/1/devices`。

| 方法和路径 | 用途与参数 |
|---|---|
| GET、POST `/devices` | 列出或登记设备。登记提交 `code`、`name`、`kind` |
| POST `/telemetry` | 上传 1 至 500 个快照，返回新增数 `accepted` 和重复数 `duplicates` |
| GET `/telemetry/receipts/{batchId}` | 运营员手工录入时在 POST 查询串带 `batchId`（小写 UUID）。响应中断用原批号查结果。details 含各设备的条数和时间范围，旧批次无明细。未查到返回 404 |
| GET `/telemetry/latest` | 每台设备按采样时间取最新快照 |
| GET `/telemetry` | 必填 `deviceCode`。可选毫秒起点 `from`（含）、终点 `to`（不含）和 `limit`，默认最近 96 点，最多 2,000 点 |
| GET `/incidents` | 未恢复告警优先，最多 500 条 |
| GET `/incidents/page` | `page` 从 1 起，`size` 为 1–100。`filter` 可选 all、active、pending、historical。支持设备编码 deviceCode 和起止毫秒 fromMs、toMs（含两端）。返回筛选总数、全站待确认及未恢复数 |
| GET `/incidents/{id}` | 按告警编号核对本站原记录 |
| POST `/incidents/{id}/ack` | 提交 1–300 字 `note`，附 `expectedRecoveredMs` 核对恢复时间。未恢复或历史补报传 0，状态已变返回 409 |
| GET `/activity` | 最近 200 条操作 |
| GET `/market/history` | 最近 100 个交割日及版本号。可传 `before=2026-08-21` 查询更早日期 |
| GET `/market/{day}` | 查询交割日及其版本。追加 `/demo` 取模拟草稿，追加 `/summary` 取最新版本摘要 |
| POST `/market/{day}/versions` | 保存 96 点计划。首次 `baseVersion` 为 0，后续传当前版本号 |
| GET `/market/{day}/versions/{v}` | 获取指定版本的计划与账单 |
| POST `/market/{day}/versions/{v}/confirm` | 确认最新版本，该交割日停止接受新版本。将末段改为 `preview` 试算或 `settle` 模拟入账 |

同条遥测有重名字段时返回 400，整批不写入。常见响应码包括 400 参数有误、401 凭据无效、403 缺少约定请求头或权限不足、404 站点不存在、409 并发或重复内容冲突、503 历史库不可用。

### 采样与告警

连续翻页时，保留首屏的 `maxId`。下一页传入该值及上一页末条的 `beforeMs`（openedMs）和 `beforeId`（id）。此时 `page` 只标记页码。按 `hasMore` 判断是否继续。若 `latestId` 大于 `maxId`，刷新首屏可查看新增告警。

设备编码长 1 至 64 位，以大写字母或数字开头，后续还可使用点、冒号、下划线和短横线。`kind` 支持 ESS、BMS、PCS、PV、METER、EMS。

上传前将示例的 `ts` 替换为设备采样时的 Unix 毫秒值，允许范围为过去 365 天至未来 5 分钟。功率单位为 kW，电量单位为 kWh。充电为负，放电和电网购电为正。

~~~json
[{"deviceCode":"ESS-01","ts":1787289300000,"loadKw":836.6,"pvKw":1216.9,"gridKw":65.7,"powerKw":-446,"soc":66.5,"temperatureC":33.8}]
~~~

同一设备、同一时刻的相同内容只计一次，内容冲突会回滚整批。单条插入语句最多写入同设备 100 个新点。样本、最新值、告警和审计在同一事务中提交。

新增样本按设备和采样时间逐点评估。触发与恢复使用采样时间，确认使用服务端处置时间。即使在同批次恢复，越限记录也会保留。缺失指标不会解除对应告警。温度和 SOC 阈值仅供软件测试，不能替代保护装置。

- `historical=false` 且 `recoveredMs` 为空表示当前仍未恢复。首站 BMS-01 在当地 2026-08-21 23:45 触发高温告警，补传更早的正常值不会使其恢复。
- `historical=true` 表示补传的旧点越限，不改变当前告警。`detectedThroughMs` 是接收该批前设备的最新采样时间，无法据此推断恢复时间，故 `recoveredMs` 留空。

### 核对模拟结算

交割日 `{day}` 按站点时区填写，例如 `2026-08-21`。只有整日 24 小时才能套用 96 点模型。每段使用起点标记的 15 分钟平均功率。例如 13:15 表示 13:15 至 13:30 的均值，演示曲线的 SOC 是段末值。现场瞬时读数须先对齐并求区间均值。

在首站交易工作台保存并确认当天的默认草稿，导入 ESS-01 的 96 点，保留偏差单价 0.60 元/kWh。试算合计应为 **1,116.64 元**。只有确认模拟入账才会生成账单。已结算版本以相同输入重试会返回原账单，改动计量、单价或来源会产生冲突。

## 连接 MySQL 和 TDengine

1. 按同级部署仓库的 `onf-energy-deploy/docs/deploy.md` 准备双库，核对 [live 配置](src/main/resources/application-live.yml) 中的 `ONF_DB_*` 和 `ONF_TD_*`。升级时同步更新控制台、巡站、网关和部署配置。本版使用 `onfenergy` 配置命名空间，已有数据库不会自动改名，尤其要核对 `ONF_DB_URL` 和 `ONF_TD_DATABASE`。
2. 每个实例通过 `ONF_TENANT_ID` 绑定一个租户，默认 1。共用 MySQL 时为不同租户分别运行实例，隔离凭证与应用网络。为下表各启用角色提供互不相同的高熵随机令牌，长度 32 至 160，限英文字母、数字和 `_.~-`。
3. 在 JAR 启动命令末尾加 `--spring.profiles.active=live`。API 请求还需携带 `Authorization: Bearer <token>`，请勿把令牌写入 URL 或仓库。用 operator 身份访问 `/api/me`，核对租户及 `demo: false`。

| 角色 | 环境变量 | 权限 |
|---|---|---|
| operator | `ONF_OPERATOR_TOKEN`（必填） | 本租户读写和模拟结算 |
| viewer | `ONF_VIEWER_TOKEN`（可选） | GET |
| inspector | `ONF_INSPECTOR_TOKEN`（可选） | GET 和确认告警 |
| ingest | `ONF_INGEST_TOKEN`（可选） | 仅 POST 遥测 |

浏览器控制台和 PWA 通过同源代理访问。巡站 APK 的固定资源源站为 `https://app.onfenergy.invalid`。live 仅为该来源提供跨域预检，仍需凭证。角色令牌无法区分具体操作人员。接入互联网前需在可信 HTTPS 网关设置限流、请求体限制、实名鉴权与凭证轮换。

**采集成功表示 MySQL 已保存样本。** 后台只投递本租户的数据。TDengine 确认整批行数后才清空本地载荷，每条确认 SQL 最多匹配 64 个完整键，整批一起提交。失败时按原设备和时间戳重试。租户的所有实例停机后，积压会在实例恢复后继续投递。按采样时间分批清理超过 366 天的已确认指纹，保留未确认记录。

历史查询合并本地待投与远端记录。TDengine 不可用时，历史查询返回 503，仍可查最新值。

本仓原创代码采用 [MIT](LICENSE)。第三方组件按各自许可使用。
