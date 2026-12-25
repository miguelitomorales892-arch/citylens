<div align="center">
<a id="citylens"></a>
<img src="docs/readme/citylens.svg" width="288" alt="CityLens 觅城">
<h3>AI 探店与本地生活交易平台</h3>
<p>
<picture>
  <source media="(max-width: 580px)" srcset="docs/readme/stack-mobile.svg">
  <img src="docs/readme/stack.svg" width="766" alt="Java 21、Spring Boot 4、MySQL 8、Redis、RocketMQ、Kafka、Vue、Python 3.12、FastAPI、LangGraph、Milvus 2.6、Nginx、Docker">
</picture>
</p>
</div>

<div align="center">

**[快速开始](#快速开始)** · **[架构图](#系统架构)** · **[助手指南](agent/README.md)** · **[压测报告](docs/seckill-load.md)**

</div>

<p align="center">
<picture>
  <source media="(max-width: 650px)" srcset="docs/readme/showcase-mobile.png">
  <img src="docs/readme/showcase.png" width="100%" alt="CityLens 本地演示。左侧为杭州探店首页，右侧的 CityLens Agent 沿用筛选条件，在地图上标出第二家店。">
</picture>
</p>

在 **CityLens（觅城）**，你可以从探店笔记找到地图上的店，比较优惠，领券后到店核销。<br>
让 **CityLens Agent** 推荐几家人均 100 元以内的餐厅，再问「第二家在哪里？」它会在地图上标出对应门店。

[界面演示](#界面演示) · [对话示例](#agent-demo) · [接口文档](docs/api.md)

## 工程亮点

- **限时抢券**　Redis Lua 原子预占库存，RocketMQ 异步履约。[两组单机压测](docs/seckill-load.md#消息服务暂停和恢复)逐笔核对了 **3,426 笔订单**，未发现超卖或重复单。
- **多级缓存**　门店详情使用 Caffeine、Memcached 和 Redis。Java 通过 Canal 跟踪 MySQL 行变更，[让相关缓存失效](#缓存与消息)。
- **笔记检索**　助手合并关键词与 Milvus 向量检索结果，引用前逐篇[复核授权和原文版本](src/main/java/com/citylens/agent/notes/NoteRegistry.java#L58-L91)。作者撤回授权后，新回答不再引用。
- **领券幂等**　普通券需本人在卡片上确认。网络中断后可[回查结果或重试](src/main/java/com/citylens/agent/checkout/CheckoutService.java#L195-L249)，重复确认会返回原订单。

## 快速开始

准备好 **Docker（Linux 容器）**、**Compose v2** 和 **Node.js 18+**。首次运行需要联网，无需模型密钥。新环境默认使用模拟付款，仅供本机演示。已有数据请先看[保留数据升级](#upgrade)。

<details>
<summary><strong>源码 ZIP、端口冲突与模型配置</strong></summary>

[下载源码 ZIP](https://github.com/miguelitomorales892-arch/citylens/archive/refs/heads/main.zip)，解压后进入含有 `pom.xml` 的根目录，跳过下面的前两条命令。

若 8080 或 8081 已被占用，或希望首次建库就使用百炼，先在项目根目录运行 `node dev/init-env.mjs`。按需在 `.env` 中[调整端口](#常用设置)（`CITYLENS_WEB_PORT` 和 `CITYLENS_API_PORT`）或[填写密钥](#模型密钥与自动降级)，再执行 `node dev/start.mjs`。

</details>

```bash
git clone https://github.com/miguelitomorales892-arch/citylens.git
cd citylens
node dev/start.mjs
```

看到「Java 已就绪」和「示例索引 ready」后，打开[觅城首页](http://127.0.0.1:8080/)。如果改过端口，请使用脚本输出的地址。

[登录并领取一张券](#试一次从探店到领券) · [试一轮对话](#agent-demo) · [核对启动状态](#启动自检) · [项目导览](#项目导览)

## 界面演示

<picture>
  <source media="(max-width: 650px)" srcset="docs/readme/mobile.png">
  <img src="docs/readme/home.png" width="100%" alt="觅城首页，顶部导航、湖边咖啡馆专题和四列探店笔记。">
</picture>

从「发现」页的杭州专题出发，按商圈、人均和优惠筛选门店。切到地图查看距离，点照片右上角的书签即可收藏。店员可以[核销到店凭证](#管理后台)，运营人员可以核对库存和异常订单。

[手机首页](docs/readme/mobile.png) · [找店筛选](docs/readme/shops.png) · [地图找店](docs/readme/map.png) · [手机地图](docs/readme/map-mobile.png) · [我的收藏](docs/readme/favorites.png) · [店铺详情](docs/readme/store.png) · [领券中心](docs/readme/voucher.png)

以上为本地运行截图。示例商户、用户和笔记均为虚构，专题和门店的摄影风格配图由 AI 生成。用户上传的图片按原图展示。

### 试一次从探店到领券

1. 在首页搜「火锅」，打开「雾屿山椒火锅」。店内有双人抵用券和免费小食券。也可以在[领券中心](http://127.0.0.1:8080/vouchers.html)按类型筛选。领券中心一次取 20 家门店，再用[一个批量请求](src/main/java/com/citylens/controller/VoucherController.java#L57)查本页在售券。限时券在创建订单时仍会校验活动时间和库存。
2. 在[登录页](http://127.0.0.1:8080/login.html)使用符合手机号格式的测试号码，点「获取验证码」。默认环境不发送真实短信。将下方的 `TEST_PHONE` 替换为刚才的测试号码，在本机读取两分钟内有效的验证码。

   ```bash
   docker compose --env-file .env -f dev/docker-compose.yml exec -T redis redis-cli GET login:code:TEST_PHONE
   ```

3. 登录后领取小食立减券，在「我的订单」切换至「可用券」，点击「出示核销凭证」。凭证仅向店员当面出示。
4. 如需测试付费券，可通过助手确认创建双人抵用券订单。先在「我的订单」核对状态为待支付，再另行确认模拟付款并查看支付流水。未核销时可申请模拟退款。

<a id="agent-demo"></a>

## 体验「问问觅城」

登录后打开首页的「问问觅城」，先问 **「找美食，评分至少 4.5，人均 100 以内」**。如果列表里至少有两家店，再问 **「第二家在哪里？」**

<picture>
  <source media="(max-width: 650px)" srcset="docs/readme/agent-map-mobile.png">
  <img src="docs/readme/agent-map.png" width="100%" alt="觅城助手沿用人均 100 元以内、评分至少 4.5 的筛选条件，回答第二家是青瓦寿司屋，并在地图上高亮 2 号标记。">
</picture>

截图使用本地示例数据，未配置模型密钥。助手记住了上一轮的条件。地图上的 **2 号标记** 对应当时列表里的青瓦寿司屋，翻页或重新筛选后，编号会随当前列表变化。

[手机端演示](agent/README.md#citylens-agent) · [按条件找店](docs/readme/agent-search-mobile.png) · [追问位置](docs/readme/agent-map-mobile.png) · [核对笔记原文](docs/readme/agent-notes-mobile.png)

## CityLens Agent 能做什么

| 你想做什么 | 怎样操作 | 助手如何处理 |
| --- | --- | --- |
| 看对话进度 | 提问后等待超过一秒 | [SSE](agent/README.md#等待时能看到什么)只显示本轮实际阶段，断流不会重发问题 |
| 放宽一个条件 | 没有匹配时查看「只改一项，重新找店」 | 分别试查距离或人均上限，保留锁定条件，点击后才更改 |
| 按场景找店 | 问「今晚九点还能吃饭，最好安静」 | 门店登记的营业时段和笔记里的环境描述分开判断 |
| 比较门店 | 在同一页勾选 2～3 家，点「对比已选门店」 | 对照评分、人均、优惠、已授权定位下的距离及笔记依据 |
| 让自己的笔记可被引用 | [预览正文，逐篇授权](agent/README.md#permission) | 发布不会自动授权。授权后其他人可能看到片段，撤回后不再用于新的引用 |
| 领取或购买普通券 | 在支持的券卡上[核对条款并点击确认](agent/README.md#checkout) | 免费券直接领取，付费券只创建待支付订单。付款要到订单页另行操作 |

助手可以核对六张示例普通券。只有本人在卡片上确认后才会领券或创建待支付订单。助手不代抢限时券，也不会替你付款、核销或退款。

<details>
<summary><strong>继续试一轮对话，比较优惠、核对笔记和查看订单</strong></summary>

| 操作 | 可以看到什么 |
| --- | --- |
| 输入「找美食，评分至少4.5，人均100以内」 | 查看符合条件的门店，可切到地图查看位置 |
| 至少有两家时，追问「第二家在哪里」 | 沿用当前页的编号，核对店名和地址 |
| 追问「对比第1家和第2家，整单200元，哪家用券更省」 | 用同一笔账单比较。示例券仅核准购买条款，无法确定整单适用性时不计算节省金额 |
| 点击「清空对话」，再问「今晚九点还能吃饭，最好安静」 | 核对登记营业时段，查看笔记对环境的描述 |
| 清空后再问「美食，必须有包厢」 | 只有明确支持的授权笔记才能作为依据。新环境尚无授权时，可能没有符合要求的结果 |
| 打开「授权」→「笔记授权」 | 选一篇本人发布的简短中文笔记，预览后再决定是否授权。清空对话不会撤回笔记授权 |
| 清空后问「浮灯里美食」，按编号查雾屿山椒火锅的券，点「核对免费领取」 | 查看小食立减券的门店、面额和使用条件。仅查看确认卡不会领券 |
| 有领券记录后，点击「查抢券进度」或「选择我的订单」 | 查看本人记录，核对抢券是否受理、是否建单、付款状态与订单流水 |

助手会区分在售券、抢券入口是否开放和本人持有情况。登记营业时间和探店笔记无法证明门店此刻接单或有空位。

</details>

### 一次追问如何得到答案

1. **保留筛选条件。** Java 验证会话，按轮次记录条件和用户看到的列表。「第二家在哪里」沿用那一页的编号。新一轮改预算时，其他已确认条件可以继续使用。
2. **核对门店事实。** 需要解析的问题由 Python 返回结构化意图。Java 在本站查询门店、券和本人订单，校验权限、时效和数据范围。定位与个性化授权只在本次对话中有效。
3. **找出笔记依据。** 例如问「美食，必须有包厢」时，系统先筛选门店，再将关键词结果与 Milvus 向量结果按店铺合并。Java 回读对应原文，核对门店、时段和支持或反对的描述。相似度高的片段仍可能说的是「没有包厢」。
4. **展示可核对的结果。** 点击「核对原文」查看片段。遇到说法冲突、证据不足或本轮未查完，页面会说明范围。订单类问题可通过「选择我的订单」核对本站记录，输入「确认」不会触发领取或建单。

更多示例与实现细节见[对话示例](agent/README.md#tour)、[对话时序和源码](agent/README.md#protocol)、[笔记与检索规则](agent/README.md#notes)、[验证和排错](agent/README.md#checks)。

[助手设计与测试](agent/README.md) · [对话界面](frontend/scripts/agent/guide.js) · [Java 对话入口](src/main/java/com/citylens/controller/AgentTurnController.java) · [意图解析](agent/app/services/planner.py) · [授权笔记检索](agent/app/consumers/note_index.py)

## 项目导览

| 想了解什么 | 推荐从这里开始 |
| --- | --- |
| 浏览应用 | [项目功能](#项目功能) · [界面演示](#界面演示) · [对话助手](#agent-demo) |
| 对照网页与服务端 | [前后端对照](docs/frontend-coverage.md) · [接口索引](docs/api.md) · [对话接口](docs/api.md#对话助手) |
| 跑通一次完整体验 | [启动服务](#快速开始) → [核对网页和 API](#启动自检) → [领取一张券](#试一次从探店到领券) |
| 读懂一次门店查询 | [请求路径](#系统架构) → [源码导航](#源码导航) → [缓存更新](#缓存与消息) |
| 看高并发下会不会多扣库存 | [受理与建单时序](#抢券与履约) → [异常恢复](#中断后谁来接手) → [逐单核对与复测](docs/seckill-load.md) |
| 管理门店与优惠券 | [后台权限](#管理后台) · [设置管理员](#配置管理员) · [测试支付](#常用设置) |
| 配置本地环境 | [升级已有数据](#upgrade) · [模型密钥](#模型密钥与自动降级) · [向量索引](#验证向量索引) · [停止与再启动](#停止与再次启动) |
| 做回归与故障实验 | [缓存与消息](#缓存与消息) · [压测与恢复](#压测与故障恢复) · [构建与测试](#构建与测试) |

## 项目功能

| 场景 | 能做什么 | 实现入口 |
| --- | --- | --- |
| 问问觅城 | 按场景找店，调整条件，对比多家门店，核对笔记、优惠券和本人订单进度 | [对话界面](frontend/scripts/agent/guide.js) · [Java 接口](src/main/java/com/citylens/controller/AgentTurnController.java) · [助手指南](agent/README.md) |
| 找店 | 在列表和地图之间切换，按距离、价格或评分排序，筛选商圈和有券门店 | [店铺查询](src/main/java/com/citylens/service/impl/ShopServiceImpl.java) |
| 收藏 | 分别收藏店铺和笔记，按时间倒序翻页或取消收藏，仅本人可见 | [收藏服务](src/main/java/com/citylens/service/impl/FavoriteServiceImpl.java) · [收藏页](frontend/scripts/favorites.js) |
| 分享 | 发布图文笔记、搜索店内笔记、关注作者、查看共同关注、点赞和回复，接收站内消息 | [探店笔记](src/main/java/com/citylens/service/impl/BlogServiceImpl.java) · [消息订阅](src/main/java/com/citylens/service/impl/InboxStreamServiceImpl.java) |
| 领券 | 领取普通券、参加限时抢券、跟踪进度，查看订单状态流水 | [订单](src/main/java/com/citylens/controller/VoucherOrderController.java) · [限时抢券](src/main/java/com/citylens/service/impl/SeckillServiceImpl.java) |
| 到店 | 持券人出示短时凭证，店员按门店授权核销，商家查看经营数据 | [核销](src/main/java/com/citylens/controller/VoucherUseController.java) · [经营看板](src/main/java/com/citylens/controller/MerchantController.java) |
| 管理 | 维护门店、发放普通券与限时券、查看经营数据、核对库存、复核异常任务和投递事件 | [管理后台](#管理后台) · [运营接口](src/main/java/com/citylens/reliability/OperationsController.java) |

## 系统架构

从左上角的 **浏览器** 开始，沿蓝色箭头经过 **Nginx** 到达 **Java**。Java 框内的每一行都属于同一个 Spring Boot 服务。绿色箭头表示数据读写和缓存更新，橙色表示消息投递与消费，紫色表示助手调用。虚线标出启动校验和可选的在线模型请求。

<picture>
  <source media="(max-width: 760px)" srcset="docs/readme/architecture-mobile.svg">
  <img src="docs/readme/architecture.svg" width="100%" alt="浏览器与 Java 经 Nginx 收发请求和响应。Java 读写 MySQL、Memcached 和 Redis，从 Canal 拉取变更，向 RocketMQ 与 Kafka 投递并消费消息。Java 按需调用 Python 解析条件或检索笔记，拿到候选片段编号后复核原文与授权。">
</picture>

<div align="center">

[横版大图](docs/readme/architecture.svg) · [竖版大图](docs/readme/architecture-mobile.svg) · [Mermaid 源码](docs/readme/architecture.mmd)

</div>

<details>
<summary><strong>展开横向关系图，跟着箭头查看各服务的请求和返回</strong></summary>

```mermaid
---
config:
  flowchart:
    curve: basis
    nodeSpacing: 58
    rankSpacing: 72
  theme: base
  themeVariables:
    edgeLabelBackground: "#ffffff"
    lineColor: "#496994"
    textColor: "#10234a"
---
flowchart LR
    UI["浏览器 · Vue"] -->|"页面和 /api 请求"| NG["Nginx"]
    NG -->|"去掉 /api 前缀"| APP["Java 21 · Spring Boot 4"]
    APP -->|"意图解析、检索与同步"| AG["Python 3.12 · FastAPI · LangGraph"]
    AG <-->|"建库与向量召回"| MV[("Milvus 2.6.10")]
    AG <-->|"授权片段与版本"| IDX[("SQLite · 本机增量索引")]
    AG -.->|"启动时读取并校验"| SNAP["合成笔记快照"]
    AG -.->|"有密钥时解析公开问句"| DS["DeepSeek"]
    AG -.->|"有密钥时编码合成快照"| BL["百炼"]
    APP <-->|"MyBatis-Plus"| DB[("MySQL 8")]
    APP <-->|"共享门店缓存"| MC[("Memcached")]
    APP <-->|"会话、GEO、Lua、Stream"| RD[("Redis")]
    DB -->|"binlog 行变更"| CDC["Canal"]
    CDC -->|"Java 拉取变更，缓存失效"| APP
    APP -->|"投递履约与延迟任务"| MQ["RocketMQ"]
    MQ -->|"Java 消费、去重后执行"| APP
    APP -->|"行为与笔记分主题投递"| KF["Kafka"]
    KF -->|"统计、热榜与笔记同步"| APP
    AG -->|"条件与片段标识"| APP
    APP -->|"JSON 或 SSE 事件"| NG
    NG -->|"静态资源、数据与事件"| UI

    classDef web fill:#edf4ff,stroke:#7096ed,color:#143980,stroke-width:1.5px
    classDef core fill:#2652dc,stroke:#1f4aca,color:#ffffff,stroke-width:2px
    classDef agent fill:#f5f1ff,stroke:#a891e5,color:#54289b,stroke-width:1.5px
    classDef data fill:#e9faf6,stroke:#51aa9e,color:#005d54,stroke-width:1.5px
    classDef queue fill:#fff5e7,stroke:#ed9b50,color:#853600,stroke-width:1.5px
    class UI,NG web
    class APP core
    class AG,MV,IDX,SNAP,DS,BL agent
    class DB,MC,RD,CDC data
    class MQ,KF queue
    linkStyle 0,1,18,19 stroke:#376bd9,stroke-width:2px
    linkStyle 2,3,4,5,6,7,17 stroke:#8862cd,stroke-width:2px
    linkStyle 8,9,10,11,12 stroke:#0b9180,stroke-width:2px
    linkStyle 13,14,15,16 stroke:#db7727,stroke-width:2px
```

</details>

### 沿着箭头看三个例子

**问「哪家店有包厢？」**　浏览器 → Nginx → Java ⇄ Python

1. 浏览器提交 `POST /api/agent/turns`。[Nginx](dev/nginx.conf) 去掉 `/api` 前缀，把请求交给 Java。
2. Java 核对会话，按需调用 Python [解析条件、检索笔记](agent/README.md#protocol)。Python 结合 SQLite 和 Milvus 返回候选片段编号和版本。
3. Java [复核授权和原文](src/main/java/com/citylens/agent/notes/NoteRegistry.java#L58-L91)后返回答案。[SSE](agent/README.md#等待时能看到什么) 只传本轮进度，完整答案由原请求或回查接口返回。

**门店搬家后，旧位置怎么清掉？**　MySQL → Canal → Java → 缓存

1. MySQL 把门店坐标变更写入 binlog，Canal 订阅这条变更。
2. [Java 主动拉取变更](src/main/java/com/citylens/cache/CanalCacheConsumer.java)，[清理门店详情缓存和相关地理索引](src/main/java/com/citylens/cache/CacheChangeProjector.java)。
3. 再查详情时，按[缓存读取顺序](#缓存与消息)查找数据。请求内缓存、Caffeine、Memcached 和 Redis 都没有命中时，再查 MySQL。

**抢券后拿到订单号，就算建单成功了吗？**　Redis → Java → RocketMQ → Java → MySQL

1. 默认配置下，Redis Lua 预占限时券库存并写入 Stream。此时拿到订单号只代表请求已受理。
2. Java 消费 Stream、登记预约并将履约任务写入 Outbox。[投递程序](src/main/java/com/citylens/service/impl/OutboxRelayServiceImpl.java)把任务发往 RocketMQ。
3. Java 消费消息，去重后扣库存并建单。[预约状态](#抢券与履约)变为 `SUCCESS` 表示订单已落库。支付状态需要另查。

Kafka 分开传递行为事件和笔记变更。Java 消费后更新统计和热榜，或通过[笔记同步任务](src/main/java/com/citylens/agent/notes/NoteSyncJob.java)向 Python 发送已核对的授权片段或删除指令。

**网站的基本功能不依赖对话助手。** 即使 Python 服务暂时不可用，仍可登录、找店、收藏、领券、查看订单和核销。站内授权笔记在本机处理，[在线模型](#模型密钥与自动降级)只处理允许的公开问句或合成快照。

[一键启动](#快速开始)使用[默认的 Docker Compose 配置](dev/docker-compose.yml)。Docker 会启动 Nginx，并将 [前端目录](frontend/) 和 [Nginx 配置文件](dev/nginx.conf) 挂载到容器中，无需在本机单独安装 Nginx。[测试配置](dev/docker-compose.test.yml)使用独立的数据库和消息服务，仅用于集成测试和压测。

### 源码导航

<details>
<summary><strong>从页面追到控制器、业务逻辑和测试用例</strong></summary>

| 要跟踪的行为 | 网页入口 | 服务端关键位置 | 可对照的测试 |
| --- | --- | --- | --- |
| 逐篇授权与撤回 | [我的笔记授权](frontend/scripts/agent/notes.js) | [作者与版本检查](src/main/java/com/citylens/agent/notes/NotePermissionService.java) · [同步任务](src/main/java/com/citylens/agent/notes/NoteSyncJob.java) | [授权冲突](src/test/java/com/citylens/agent/notes/NotePermissionTest.java) |
| 核对普通券并确认 | [普通券确认卡](frontend/scripts/agent/checkout.js) | [报价范围](src/main/java/com/citylens/agent/tools/VoucherRules.java) · [确认与回查](src/main/java/com/citylens/agent/checkout/CheckoutService.java) | [六张示例券](src/test/java/com/citylens/agent/tools/CheckoutOffersTest.java) |
| 在地图上筛选附近门店 | [列表与筛选](frontend/scripts/shop-explorer.js) · [地图](frontend/scripts/shop-map.js) | [ShopController](src/main/java/com/citylens/controller/ShopController.java) · [ShopServiceImpl](src/main/java/com/citylens/service/impl/ShopServiceImpl.java) | [筛选边界](src/test/java/com/citylens/ShopSearchBoundaryTest.java) |
| 一次查出本页门店的券 | [门店分页与批量查券](frontend/scripts/app.js#L672-L692) | [VoucherController](src/main/java/com/citylens/controller/VoucherController.java) · [VoucherServiceImpl](src/main/java/com/citylens/service/impl/VoucherServiceImpl.java) | [批量查券](src/test/java/com/citylens/VoucherBatchIntegrationTest.java) |
| 查询抢券进度、追踪订单状态 | [预约进度](frontend/scripts/reservation.js) · [状态流水](frontend/scripts/order-history.js) | [SeckillServiceImpl](src/main/java/com/citylens/service/impl/SeckillServiceImpl.java) · [OrderTransitionServiceImpl](src/main/java/com/citylens/service/impl/OrderTransitionServiceImpl.java) | [交易全程](src/test/java/com/citylens/JourneyIntegrationTest.java) |
| 检查后台操作权限 | [后台会话](frontend/scripts/admin-access.js) · [运营操作](frontend/scripts/admin-ops.js) | [AccessGuard](src/main/java/com/citylens/reliability/AccessGuard.java) · [AdminPolicy](src/main/java/com/citylens/auth/AdminPolicy.java) | [后台权限](src/test/java/com/citylens/reliability/AdminAccessIntegrationTest.java) |

从表结构入手可以先看[初始数据](src/main/resources/db/citylens.sql)，再按版本阅读 [Flyway 迁移](src/main/resources/db/migration)。SQL 集中在 [Mapper XML](src/main/resources/mapper)，Java 接口位于 [mapper 包](src/main/java/com/citylens/mapper)。

</details>

## 管理后台

后台使用独立页面 `/admin.html`。默认没有管理员。普通顾客和只获得门店授权的店员看不到管理入口，店员仍可按原授权核销和查看本店经营数据。

| 身份 | 可操作的范围 | 服务端依据 |
| --- | --- | --- |
| 顾客 | 查看本人收藏、订单和抢券进度，出示本人的核销凭证 | [登录令牌与请求身份](src/main/java/com/citylens/utils/RefreshTokenInterceptor.java) |
| 门店操作员 | 对已授权门店进行核销、查看经营看板 | [核销校验](src/main/resources/mapper/VoucherRedemptionMapper.xml)和[商户服务](src/main/java/com/citylens/service/impl/MerchantServiceImpl.java)依据 `tb_shop_operator` 中的门店与用户关系判断 |
| 平台管理员 | 管理门店和券、复核任务、执行运营操作 | [管理员策略](src/main/java/com/citylens/auth/AdminPolicy.java)校验服务端配置的账号 ID。核销和商户看板仍需对应门店授权 |

### 配置管理员

1. 先用准备授权的账号登录。在浏览器开发者工具的网络面板中查看 `GET /api/user/me` 的响应，确认 `data.id` 对应本人。
2. 在本机 `.env` 的 `CITYLENS_ADMIN_IDS` 中填入已存在的账号 ID。多个 ID 用英文逗号分隔。
3. 在项目根目录执行 `node dev/start.mjs`。服务就绪后刷新页面，从桌面顶部导航或手机端「我的」进入「管理后台」。撤权时移除对应 ID，再执行同一命令。

<picture>
  <source media="(max-width: 650px)" srcset="docs/readme/admin-mobile.png">
  <img src="docs/readme/admin.png" width="100%" alt="觅城管理后台，门店列表及编辑、发券和统计入口。">
</picture>

截图中的管理员编号和门店均为虚构示例。新建优惠券时可预览金额和适用门店，限时券还需确认库存和服务端时区。示例环境会给新券标题加上「【演示】」前缀。

[后台会话](src/main/java/com/citylens/controller/AdminController.java)通过校验后才加载管理界面。[服务端权限校验](src/main/java/com/citylens/reliability/AccessGuard.java)覆盖每次门店和券的写入以及所有运营请求。重试、补偿和批量修复均需在后台确认，页面刷新不会执行这些操作。

## 抢券与履约

普通券先核对同一用户已有的有效订单，再写入金额与使用规则快照。限时券有独立的受理和履约步骤，客户端拿到订单号后，可订阅进度或主动查询。

```mermaid
sequenceDiagram
    participant C as 用户
    participant A as CityLens API
    participant R as Redis
    participant W as 订单服务
    participant D as MySQL
    participant Q as RocketMQ
    C->>A: 提交限时领券请求
    A->>R: Lua 检查时间、资格和库存
    R->>R: 预占库存并写入 Stream
    A-->>C: 受理成功，返回订单号
    W->>R: 读取 Stream 任务
    W->>D: 登记预约并提交
    W->>D: 在独立事务中登记 Outbox 履约任务
    D-->>W: 履约任务已提交
    W->>R: 确认 Stream 消息
    W->>Q: 投递履约消息
    Q-->>W: 消费并核对预约
    W->>D: 条件扣库存、创建订单、更新预约
    C->>A: 按订单号查询或订阅进度
    A-->>C: 返回本人预约状态
```

上图展示完整 Compose 环境中的成功路径。[Lua 脚本](src/main/resources/seckill.lua)在一次执行内完成资格校验、库存预占和入队。客户端可用 `GET /voucher-order/requests/{id}` 查询处理结果，或在同一路径后加 `/events` 订阅 SSE。预约状态 `SUCCESS` 表示订单已落库，支付结果需另查订单。

### 中断后谁来接手

| 场景 | 处理方式 | 如何核对 |
| --- | --- | --- |
| 用户抢到最后一张券后重试 | 活动有效期内，Lua 先查用户集合和用户到订单的映射，再判断余量。任一索引命中就进入原订单查询分支 | 对比两次返回的订单号，确认库存只扣一次。入口限流可能提前返回 429 |
| Redis 已预占，履约任务还未持久化 | [Stream 消费端](src/main/java/com/citylens/service/impl/SeckillServiceImpl.java)在履约任务提交后才确认消息。中断时未确认记录仍可重新处理 | 核对 Stream 待确认消息和 [预约状态](src/main/resources/mapper/SeckillReservationMapper.xml) |
| 业务消息发送失败 | [Outbox 投递任务](src/main/java/com/citylens/service/impl/OutboxRelayServiceImpl.java)按退避策略重试，达到 [10 次发送上限](src/main/java/com/citylens/messaging/DeliveryRetryPolicy.java)后转入 `REVIEW` | 管理员可查看 `GET /ops/outbox`，先定位失败原因，再决定是否重试 |
| 发送成功后未及时消费 | [超期任务](src/main/resources/mapper/BusinessOutboxMapper.xml)保留原事件编号重新排队，[消费端](src/main/java/com/citylens/service/impl/BusinessEventServiceImpl.java)按消费者组和事件编号去重 | 对照 `tb_message_inbox` 消费回执和订单状态流水，检查业务结果是否只生效一次 |
| 库存对账刚好遇到订单提交 | [库存对账查询](src/main/resources/mapper/SeckillVoucherMapper.xml)在同一数据库快照中读取库存与订单。Redis 预占和 MySQL 落库之间可能存在短时差额 | 用 `GET /ops/seckill/{id}/reconcile` 核对活动，结合待处理预约判断差额来源 |

上表描述的是 Docker Compose 默认配置下的处理流程。只有同时开启 RocketMQ 和抢券消息履约，Stream 消费端才会把任务交给业务 Outbox。关闭其中任一开关时，消费端直接调用建单逻辑。两条路径都需要处理重复投递。

## 缓存与消息

| 问题 | 处理方式 | 代码 |
| --- | --- | --- |
| 同一请求多次查店 | 详情数据依次从请求内缓存、Caffeine、Memcached、Redis 和 MySQL 读取。读取 Memcached 前还会向 Redis 查询版本，阻止过期数据回填 | [CacheClient](src/main/java/com/citylens/utils/CacheClient.java) |
| 数据库被直接更新 | Canal 订阅店铺、普通券和秒杀券三张表的行变更，触发相关缓存失效 | [CanalCacheConsumer](src/main/java/com/citylens/cache/CanalCacheConsumer.java) |
| 事务提交后消息投递失败 | 在业务事务中记录 Outbox，后台重投，消费端按事件去重 | [OutboxRelayServiceImpl](src/main/java/com/citylens/service/impl/OutboxRelayServiceImpl.java) |
| 行为事件重放 | Kafka 消费端先按事件编号去重、聚合入库，再确认消费进度 | [KafkaBehaviorTransport](src/main/java/com/citylens/analytics/KafkaBehaviorTransport.java) |

**为什么订单已经可用，热榜上的数字却还没变？** 订单履约和行为统计各有进度。RocketMQ 处理履约等业务任务，订单创建和支付再由[业务事件投影](src/main/java/com/citylens/service/impl/BusinessProjectionServiceImpl.java)写入 `tb_behavior_outbox`，等待 Kafka 消费。统计延迟时可按事件编号查看[行为发件记录和去重表](src/main/resources/mapper/BehaviorMapper.xml)。订单是否成立以订单及预约记录为准。

[门店详情浏览](src/main/java/com/citylens/service/impl/BehaviorJournalServiceImpl.java)采用尽力投递。消息服务不可用时，这类访问统计可能缺失。[评论、点赞和关注](src/main/java/com/citylens/service/impl/ActivityServiceImpl.java)等行为有持久化发件记录，可继续跟踪投递进度。

[112 个业务接口与 2 个运行状态入口](docs/api.md)按功能分组，可直接跳转到源码。访问网页代理时路径加 `/api`，直连 Java 服务时使用原路径。登录请求返回的令牌放在 `authorization` 请求头中。

[前后端接口对照表](docs/frontend-coverage.md)列出页面直连的 101 个业务接口，包括[助手的 8 个接口](agent/README.md#web-api)。其中 3 个处理对话和进度，2 个管理笔记授权，3 个处理普通券确认和结果回查。内部笔记同步接口由 Java 调用，不计入网页接口。

## 压测与故障恢复

对话助手的持续高负载容量尚未完成验证。下表仅覆盖限时抢券与消息恢复，数据来自仓库已有的[单机 Docker 压测报告](docs/seckill-load.md)。测试使用合成账号、预建登录会话和免费限时券，保留用户及全站限流，最高使用 512 个并发客户端。每组各跑 6 个场景。

| 运行条件 | 总请求 | HTTP 429 | 售罄 | 返回原单 | 唯一订单 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 正常运行 | 42,304 | 34,190 | 4,877 | 1,524 | 1,713 |
| 分别短暂停止 RocketMQ 和 Kafka 后恢复 | 42,304 | 32,807 | 5,592 | 2,192 | 1,713 |

两组额外重放了 324 条 RocketMQ 履约消息。[逐单核对程序](src/test/java/com/citylens/load/SeckillLedger.java)按订单号比对 Redis 受理、MySQL 库存和订单、RocketMQ 消费回执及 Kafka 行为事件。这两组最终未发现超卖、重复下单或受测事件缺失。

在 10,000 个账号抢 256 张券的正常场景中，入口 P95 为 133.4 毫秒，包含 7,706 次限流响应。从最后一次 HTTP 请求结束算起，全部订单落库又用时 7.559 秒，Kafka 两类行为全部入库用时 14.109 秒。三项指标分别反映入口响应、订单完成和统计追平。结果仅覆盖该配置和负载，不能直接推算生产吞吐量。

## 本地运行与配置

部分镜像使用 Linux AMD64。宿主机无需单独安装 JDK、Python、Nginx、数据库或 Milvus。[启动脚本](dev/start.mjs)会准备配置、执行 `docker compose --env-file .env -f dev/docker-compose.yml up -d --build`，再检查网页代理后的 Java 健康状态和助手的索引状态。首次构建可能需要几分钟，使用自定义端口时请打开脚本输出的地址。

新数据卷首次启动时，MySQL 导入[业务表与示例数据](src/main/resources/db/citylens.sql)，Java 执行 [Flyway 迁移](src/main/resources/db/migration)。Compose 自动准备[三张笔记表](agent/deploy/note-sync.sql)、[普通券确认表](agent/deploy/checkout.sql)、Kafka 主题 `citylens.agent.note.v1` 和持久卷 `agent-note-index`。

**示例索引就绪后，新环境仍然没有授权笔记。** 助手只引用作者逐篇授权、当前仍有效的站内笔记。启动时校验的[合成快照](src/main/resources/agent/notes.json)用于独立验证检索流程，不会填补缺少的授权内容。

<a id="upgrade"></a>

### 保留数据升级

1. 保留现有的 `.env`、`secrets/` 和 Docker 数据卷。更新源码前备份重要数据，沿用原 Compose 项目名和数据库凭据。不要运行带 `-v` 的 `down`。
2. 现有 `.env` 会保留原值。如果需要普通券确认卡，在本机设置 `CITYLENS_PAYMENT_MOCK_ENABLED=true`，保持沙箱和真实支付渠道关闭。缺少此变量或值为 `false` 时无法在助手内确认领券或建单。
3. 从项目根目录再次执行 `node dev/start.mjs`。启动流程补齐缺少的助手表和主题，保留已有笔记同步控制行，重新读取助手密钥并核对示例索引。重启期间正在处理的对话可能短暂中断。

> [!NOTE]
> [初始化脚本](dev/init-env.mjs)在本机生成五个独立的随机值，写入已忽略的 `.env`。已有文件不会被覆盖。旧环境请检查 `CITYLENS_AGENT_TOKEN` 已设置为独立随机值。已有 MySQL 数据卷的口令不会随文件自动更新。项目名为 `citylens-agent-demo`，默认只向本机映射网页和 Java API 端口。

### 模型密钥与自动降级

两个密钥相互独立。首次运行会生成两个空文件，也可以先执行 `node dev/init-env.mjs` 再填写。用文本编辑器打开对应文件，**每个文件只填一行 Key**，不加引号、变量名或 `Bearer`。保存后运行 `node dev/start.mjs`。

| `secrets/deepseek.key` | `secrets/bailian.key` | 意图解析 | 示例快照的检索方式 |
| --- | --- | --- | --- |
| 空 | 空 | 本地规则 `fixed` | 关键词 + Milvus 本地特征向量 |
| 已填 | 空 | DeepSeek | 关键词 + Milvus 本地特征向量 |
| 空 | 已填 | 本地规则 `fixed` | 关键词 + Milvus 百炼向量 |
| 已填 | 已填 | DeepSeek | 关键词 + Milvus 百炼向量 |

DeepSeek 使用 `deepseek-flash`，百炼使用 `qwen3.7-text-embedding-flash`。百炼默认连接北京地域，接入地址要求工作空间时可在 `.env` 中填写 `CITYLENS_BAILIAN_WORKSPACE_ID`。密钥文件只挂载给 Python 助手。请不要将它们或 `.env` 上传到 Git、贴在日志里或发到浏览器。

**启用在线模型可能产生费用。** DeepSeek 处理受支持的公开问句。百炼首次建库会编码允许入库的合成片段。留空时不请求相应云服务。作者授权的站内笔记始终在本机处理，使用独立集合和本地特征向量，正文不会发给外部模型。

模型超时或返回无效结果时，规划器会尝试本地规则。授权笔记的向量检索失败时，只在同一批已获授权的内容中尝试关键词匹配。若建库失败，启动脚本会报告未就绪并保留正在运行的服务。请按[助手排错指南](agent/README.md#checks)检查后重新启动。只看到 Java 正常或有分类结果，无法证明已命中向量索引。

### 验证向量索引

Milvus 使用单机模式、内嵌 etcd 和持久卷 `milvus-data`，不向宿主机开放端口。当前快照 `s6`、索引版本 `i6` 共 16 个片段，校验通过 15 个。每个向量 1024 维，使用 COSINE 相似度。存入 Milvus 的是向量、版本、摘要和片段标识，展示时由 Java 回读原文。

<details>
<summary><strong>核对示例集合，或在切换向量来源后重建</strong></summary>

```bash
docker compose --env-file .env -f dev/docker-compose.yml exec -T agent python -B -m app.rag.index verify
docker compose --env-file .env -f dev/docker-compose.yml logs --tail=40 agent
```

第一条命令只校验，不调用模型。预期看到 `passed=true`、`count=15`。本地和百炼分别使用 `citylens_notes_local_s6_i6` 和 `citylens_notes_bailian_s6_i6`。切换提供方时，已有匹配集合会复用，缺少的集合会自动创建。第二条命令可查看示例索引的启动日志。要确认网页实际使用了作者授权的内容，请完成[授权、引用、撤回验证](agent/README.md#permission)。

</details>

### 停止与再次启动

在仓库根目录执行 `docker compose --env-file .env -f dev/docker-compose.yml down` 可停止并移除这套容器。保留项目目录、`.env` 和命名卷，之后运行 `node dev/start.mjs` 即可复用已有数据。请勿附加 `-v`，该选项会删除本项目的数据卷。

### 启动自检

静态页面可能先于 Java 服务就绪。下面的检查使用默认端口，不会下单。助手体验需要登录。如果修改了端口，请同时替换链接中的端口号。

| 检查 | 正常结果 | 出现偏差时先查什么 |
| --- | --- | --- |
| 首页「问问觅城」 | 登录后问「看看有哪些店铺分类」，显示分类卡片 | 若普通找店正常，先检查 `agent` 的健康状态、Java 到助手的连接和共享令牌 |
| `docker compose --env-file .env -f dev/docker-compose.yml ps -a` | 数据库和消息服务正常运行。`agent-schema` 和名称带 `init` 的一次性初始化容器成功后会以 0 退出 | 查看退出码非 0 的初始化容器日志，确认镜像、依赖和数据卷可用 |
| [Java 健康检查](http://127.0.0.1:8081/actuator/health) | 返回 `status: UP` | 检查 Java 日志中的第一条启动错误、数据库连接和迁移结果 |
| [直连分类列表](http://127.0.0.1:8081/shop-type/list) 与 [代理分类列表](http://127.0.0.1:8080/api/shop-type/list) | 两边的 `success` 都为 `true`，分类 ID 和名称一致 | 仅代理失败时检查网页端口和 `/api` 转发。两边都失败时先查 Java 服务 |
| [后台会话](http://127.0.0.1:8080/api/admin/session) | 未附带登录令牌时返回 HTTP 401 | 登录后仍需由后台页面在请求中携带令牌。普通账号会收到 HTTP 403 |

若首页能加载但请求返回 502，可先用 `docker compose --env-file .env -f dev/docker-compose.yml logs --tail=100 java web` 对照两个服务的日志。已有数据卷遇到认证失败时，先核对创建数据卷时的凭据，保留原数据。

### 地图与收藏

打开[地图找店](http://127.0.0.1:8080/shop-list.html?view=map)，可以拖动和缩放地图，点击聚合标记展开相邻门店。地图展示已加载的门店，加载更多后会补入新标记。在详情页点「返回地图」可恢复筛选、选中的门店和最多 5 页结果。

底图为[杭州城区的本地矢量数据](frontend/assets/map/README.md)，无需地图密钥。示例店铺的名称、地址和坐标仅用于功能演示。点击「我的位置」才会请求浏览器定位，在本页标出位置和直线距离。分类下选择「离我最近」时，网页会把本次经纬度发给本站附近门店接口，不写入页面链接。拒绝定位仍可浏览地图。

登录后在列表、地图或详情页点击书签，进入[个人中心 → 我的收藏](http://127.0.0.1:8080/info.html?tab=favorites)即可按店铺和笔记分别查看。已有环境重启更新后的 Java 服务时，Flyway 会自动执行 [V25 收藏表迁移](src/main/resources/db/migration/V25__favorites.sql)。

### 常用设置

| `.env` 变量 | 默认值 | 用途 |
| --- | --- | --- |
| `CITYLENS_WEB_PORT` / `CITYLENS_API_PORT` | 8080 / 8081 | 网页和 API 端口 |
| `CITYLENS_ADMIN_IDS` | 空 | 管理员 ID，多个用逗号隔开。通过登录后的 `GET /user/me` 获取本人 ID |
| `CITYLENS_PAYMENT_MOCK_ENABLED` | 新生成的配置为 `true` | 本地模拟付款及助手普通券确认。已有配置按原值执行 |

修改后重新执行 `node dev/start.mjs`。邮箱验证码需自行配置 SMTP，支付宝沙箱需要单独的沙箱账号、密钥和回调地址。默认环境仅供本地演示，无真实收款或短信服务。

<details>
<summary><strong>启动本地监控与停止服务</strong></summary>

```bash
# 启用本地 Prometheus 与 Alertmanager
docker compose --env-file .env -f dev/docker-compose.yml --profile monitoring up -d

# 停止服务并保留数据卷
docker compose --env-file .env -f dev/docker-compose.yml --profile monitoring down
```

</details>

### Canal 升级

新环境直接使用 `node dev/init-env.mjs` 生成的配置即可。Canal 在向 MySQL 注册副本时要求口令不超过 32 个 ASCII 字符。初始化脚本用 24 个随机字节生成 32 个字符，并保留已有 `.env` 文件。

<details>
<summary><strong>处理已有 Canal 配置的口令和读取权限</strong></summary>

如果 Canal 报错 `too long 'report-password'`，请只将本机 `.env` 的 `CANAL_PASSWORD` 换成 32 位随机字符串，可使用字母、数字、点、下划线和连字符。若出现枚举 `performance_schema` 被拒绝的错误，下面的命令也会补齐读取 `setup_consumers.NAME` 的权限。

已有数据卷且已创建 `canal` 账户时，在可短暂停服的时间执行以下命令。它们会重建相关容器，按当前配置更新该账户并保留数据卷。若需要升级独立测试环境，把文件名换成 `dev/docker-compose.test.yml`。

```bash
docker compose --env-file .env -f dev/docker-compose.yml up -d --wait mysql
docker compose --env-file .env -f dev/docker-compose.yml exec -T mysql sh /docker-entrypoint-initdb.d/02-canal.sh --update-existing
docker compose --env-file .env -f dev/docker-compose.yml up -d canal
```

</details>

## 构建与测试

当前源码包含[找店条件与场景](src/test/java/com/citylens/agent/ShopPlan12Test.java)、[多店对比](src/test/java/com/citylens/agent/orchestration/ShopComparisonTest.java)、[作者授权](src/test/java/com/citylens/agent/notes/NotePermissionTest.java)、[笔记增量同步](src/test/java/com/citylens/agent/notes/NoteSyncTest.java)和[普通券确认](src/test/java/com/citylens/agent/checkout/CheckoutTest.java)用例。[启动测试](agent/tests/model/test_startup.py)覆盖密钥组合、冷启动重试、关键词回退和向量接口异常。离线测试使用模拟响应。

使用 JDK 21、Maven 3.9 和 Node.js 18+。前端依赖在本地提供，无需先执行 `npm install`。[Python 离线测试](agent/README.md#离线测试)另需 Python 3.12 和 uv。

```bash
mvn clean package
npm --prefix frontend run check
npm --prefix frontend test
node dev/check-frontend-api.mjs
node --test agent/tests/ui/progress.test.mjs agent/tests/ui/choices.test.mjs agent/tests/ui/compare.test.mjs agent/tests/ui/notes.test.mjs agent/tests/ui/checkout.test.mjs
```

默认 Maven 构建执行 Checkstyle 和独立测试。集成测试会清理专用库中的测试数据，使用单独的 [Compose 测试环境](dev/docker-compose.test.yml) 运行。

```bash
docker compose --env-file .env -f dev/docker-compose.test.yml run --rm test
docker compose --env-file .env -f dev/docker-compose.test.yml down
```

常规回归不会启动大规模压测。需要复测时按[独立压测步骤](docs/seckill-load.md#本地复测)创建单独的 Compose 项目，使用其中的临时数据库和消息服务。只在这套临时环境里执行故障演练。

[RocketMQ 集成测试](src/test/java/com/citylens/messaging/RocketMqIntegrationTest.java)使用实际的业务和延时主题，检查重复消费、投递恢复、到期关单和抢购履约。其中 `orderAndPaymentTravelThroughRocketMqThenKafka` 在同一笔订单上核对 RocketMQ 消费回执、Kafka 发送确认及最终的下单与模拟付款记录。[Kafka 集成测试](src/test/java/com/citylens/analytics/KafkaBehaviorIntegrationTest.java)还核对重放消息的分区位点、统计去重和异常隔离。

可从[端到端交易测试](src/test/java/com/citylens/JourneyIntegrationTest.java)、[库存与重复提交测试](src/test/java/com/citylens/reliability/ReliabilityIntegrationTest.java)和[消息消费测试](src/test/java/com/citylens/messaging/MessagingIntegrationTest.java)查看具体断言。

## 地图与前端资源

地图使用 [Leaflet 1.9.4](frontend/vendor/leaflet/LICENSE)，底图来自 [OpenFreeMap](https://openfreemap.org/) 和 [OpenStreetMap 贡献者](https://www.openstreetmap.org/copyright)，数据采用 [OpenMapTiles](https://openmaptiles.org/) 的图层结构。

前端使用 [Vue](frontend/vendor/vue.LICENSE.txt) 和 [Element UI 图标](frontend/vendor/element-ui.LICENSE.txt)。专题和登录页标题使用本地的 [Noto Serif SC](https://github.com/google/fonts/tree/main/ofl/notoserifsc) 字体子集，按 [SIL Open Font License](frontend/vendor/NotoSerifSC-OFL.txt) 分发。

<div align="center">

[返回顶部](#citylens)　·　[接口索引](docs/api.md)　·　[CityLens Agent 指南](agent/README.md)

</div>
