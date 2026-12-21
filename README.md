<div align="center">

<h1><img src="frontend/assets/favicon.svg" width="32" alt=""> 觅城 · CityLens</h1>

**从一篇探店笔记找到街角小店，领一张券，约朋友一起去。**

![Java 21、Spring Boot 4、MySQL、Redis、RocketMQ、Kafka、Vue](docs/readme/stack.svg)

[**快速开始**](#快速开始)　·　[**界面演示**](#界面演示)　·　[**前后端对照**](docs/frontend-coverage.md)　·　[**接口索引**](docs/api.md)　·　[**下载源码 ZIP**](https://github.com/miguelitomorales892-arch/citylens/archive/refs/heads/main.zip)

[项目功能](#项目功能) · [管理后台](#管理后台) · [抢券与履约](#抢券与履约) · [缓存与消息](#缓存与消息) · [构建与测试](#构建与测试)

</div>

## 界面演示

在「发现」页翻看本周的杭州专题，或从笔记封面上的店名找到感兴趣的店。在「找店」筛选商圈、人均和优惠，再切到地图看看它们离得多近。点照片右上角的书签，就能在「我的收藏」中找到店铺和笔记。

<picture>
  <source media="(max-width: 650px)" srcset="docs/readme/mobile.png">
  <img src="docs/readme/home.png" width="100%" alt="觅城首页，顶部导航、湖边咖啡馆专题和四列探店笔记。">
</picture>

[查看手机首页](docs/readme/mobile.png) · [查看找店筛选](docs/readme/shops.png) · [地图找店](docs/readme/map.png) · [手机地图](docs/readme/map-mobile.png) · [我的收藏](docs/readme/favorites.png) · [查看店铺详情](docs/readme/store.png) · [查看领券中心](docs/readme/voucher.png)

以上为本地运行截图。示例商户、用户和笔记均为虚构，专题和门店的摄影风格配图由 AI 生成。用户上传的图片按原图展示。

## 项目功能

| 场景 | 能做什么 | 实现入口 |
| --- | --- | --- |
| 找店 | 在列表和地图之间切换，按距离、价格或评分排序，筛选商圈和有券门店 | [店铺查询](src/main/java/com/citylens/service/impl/ShopServiceImpl.java) |
| 收藏 | 分别收藏店铺和笔记，按时间倒序翻页或取消收藏，仅本人可见 | [收藏服务](src/main/java/com/citylens/service/impl/FavoriteServiceImpl.java) · [收藏页](frontend/scripts/favorites.js) |
| 分享 | 发布图文笔记、搜索店内笔记、关注作者、查看共同关注、点赞和回复，接收站内消息 | [探店笔记](src/main/java/com/citylens/service/impl/BlogServiceImpl.java) · [消息订阅](src/main/java/com/citylens/service/impl/InboxStreamServiceImpl.java) |
| 领券 | 领取普通券、参加限时抢券、跟踪进度，查看订单状态流水 | [订单](src/main/java/com/citylens/controller/VoucherOrderController.java) · [限时抢券](src/main/java/com/citylens/service/impl/SeckillServiceImpl.java) |
| 到店 | 持券人出示短时凭证，店员按门店授权核销，商家查看经营数据 | [核销](src/main/java/com/citylens/controller/VoucherUseController.java) · [经营看板](src/main/java/com/citylens/controller/MerchantController.java) |
| 管理 | 维护门店、发放普通券与限时券、查看经营数据、核对库存、复核异常任务和投递事件 | [管理后台](#管理后台) · [运营接口](src/main/java/com/citylens/reliability/OperationsController.java) |

## 快速开始

准备 Docker Compose v2 和 Node.js 18 或更高版本。在仓库根目录执行以下命令。首次启动会下载镜像和 Maven 依赖，部分中间件镜像使用 Linux AMD64。

```bash
git clone https://github.com/miguelitomorales892-arch/citylens.git
cd citylens
node dev/init-env.mjs
docker compose --env-file .env -f dev/docker-compose.yml up -d
docker compose --env-file .env -f dev/docker-compose.yml logs -f java
```

看到 `Started CityLensApplication` 后，用 Ctrl+C 退出日志查看。打开 [觅城首页](http://127.0.0.1:8080/)，或访问 [健康检查](http://127.0.0.1:8081/actuator/health)。首次启动由 MySQL 导入[建表脚本与示例数据](src/main/resources/db/citylens.sql)，应用再执行 [Flyway 迁移](src/main/resources/db/migration)。

> [!NOTE]
> [初始化脚本](dev/init-env.mjs)在本机生成四个独立的随机值，写入已忽略的 `.env`。已有文件会保留。请妥善保存它，已有 MySQL 数据卷的口令不会随文件自动更新。开发环境仅向本机映射网页和 API 端口。

### 地图与收藏

打开[地图找店](http://127.0.0.1:8080/shop-list.html?view=map)，可以拖动和缩放地图，点击聚合标记展开相邻门店。地图展示已加载的门店，加载更多后会补入新标记。在详情页点「返回地图」可恢复筛选、选中的门店和最多 5 页结果。

底图为[杭州城区的本地矢量数据](frontend/assets/map/README.md)，无需地图密钥。示例店铺的名称、地址和坐标仅用于功能演示。点击「我的位置」才会请求浏览器定位，在本页标出位置和直线距离。分类下选择「离我最近」时，网页会把本次经纬度发给本站附近门店接口，不写入页面链接。拒绝定位仍可浏览地图。

登录后在列表、地图或详情页点击书签，进入[个人中心 → 我的收藏](http://127.0.0.1:8080/info.html?tab=favorites)即可按店铺和笔记分别查看。已有环境重启更新后的 Java 服务时，Flyway 会自动执行 [V25 收藏表迁移](src/main/resources/db/migration/V25__favorites.sql)。

### 试一次从探店到领券

1. 在首页搜「火锅」，打开「雾屿山椒火锅」。店内有双人抵用券和免费小食券。也可以在[领券中心](http://127.0.0.1:8080/vouchers.html)按类型筛选。领券中心一次取 20 家门店，再用[一个批量请求](src/main/java/com/citylens/controller/VoucherController.java#L57)查本页在售券。限时券在创建订单时仍会校验活动时间和库存。
2. 在[登录页](http://127.0.0.1:8080/login.html)使用符合手机号格式的测试号码，点「获取验证码」。默认环境不发送真实短信。将下方的 `TEST_PHONE` 替换为刚才的测试号码，在本机读取两分钟内有效的验证码。

   ```bash
   docker compose --env-file .env -f dev/docker-compose.yml exec -T redis redis-cli GET login:code:TEST_PHONE
   ```

3. 登录后领取小食券，在「我的订单」切换至「可用券」，点击「出示核销凭证」。凭证仅向店员当面出示。
4. 如需测试付费券，先开启下方的本地模拟付款，再创建双人抵用券订单。在订单页确认模拟付款后可以查看支付流水，未核销时可申请模拟退款。默认不开启模拟付款。

### 常用设置

| `.env` 变量 | 默认值 | 用途 |
| --- | --- | --- |
| `CITYLENS_WEB_PORT` / `CITYLENS_API_PORT` | 8080 / 8081 | 网页和 API 端口 |
| `CITYLENS_ADMIN_IDS` | 空 | 管理员 ID，多个用逗号隔开。通过登录后的 `GET /user/me` 获取本人 ID |
| `CITYLENS_PAYMENT_MOCK_ENABLED` | false | 开启本地模拟付款 |

修改后重新执行 `up -d`。邮箱验证码需自行配置 SMTP，支付宝沙箱需要单独的沙箱账号、密钥和回调地址。默认环境仅供本地演示，无真实收款或短信服务。

```bash
# 启用本地 Prometheus 与 Alertmanager
docker compose --env-file .env -f dev/docker-compose.yml --profile monitoring up -d

# 停止服务并保留数据卷
docker compose --env-file .env -f dev/docker-compose.yml --profile monitoring down
```

### Canal 升级

新环境直接使用 `node dev/init-env.mjs` 生成的配置即可。Canal 在向 MySQL 注册副本时要求口令不超过 32 个 ASCII 字符。初始化脚本用 24 个随机字节生成 32 个字符，并保留已有 `.env` 文件。

旧版若出现 `too long 'report-password'`，请只将本机 `.env` 的 `CANAL_PASSWORD` 换成 32 位随机字符串，可使用字母、数字、点、下划线和连字符。若出现枚举 `performance_schema` 被拒绝的错误，下面的命令也会补齐读取 `setup_consumers.NAME` 的权限。

已有数据卷且已创建 `canal` 账户时，在可短暂停服的时间执行以下命令。它们会重建相关容器，按当前配置更新该账户并保留数据卷。若需要升级独立测试环境，把文件名换成 `dev/docker-compose.test.yml`。

```bash
docker compose --env-file .env -f dev/docker-compose.yml up -d --wait mysql
docker compose --env-file .env -f dev/docker-compose.yml exec -T mysql sh /docker-entrypoint-initdb.d/02-canal.sh --update-existing
docker compose --env-file .env -f dev/docker-compose.yml up -d canal
```

## 管理后台

后台使用独立页面 `/admin.html`。默认没有管理员。普通顾客和只获得门店授权的店员看不到管理入口，店员仍可按原授权核销和查看本店经营数据。

1. 先用准备授权的账号登录。在浏览器开发者工具的网络面板中查看 `GET /api/user/me` 的响应，确认 `data.id` 对应本人。
2. 在本机 `.env` 的 `CITYLENS_ADMIN_IDS` 中填入已存在的账号 ID。多个 ID 用英文逗号分隔。直接运行 Java 时使用环境变量 `CITYLENS_CATALOG_ADMIN_IDS`。
3. 在项目根目录执行 `docker compose --env-file .env -f dev/docker-compose.yml up -d java`。服务就绪后刷新页面，从桌面顶部导航或手机端「我的」进入「管理后台」。撤权时移除对应 ID，再执行同一命令。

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
    W->>D: 保存预约与 Outbox 任务
    W->>Q: 投递履约消息
    Q-->>W: 消费并核对预约
    W->>D: 条件扣库存、创建订单、更新预约
    C->>A: 按订单号查询或订阅进度
    A-->>C: 返回本人预约状态
```

上图展示完整 Compose 环境中的成功路径。[Lua 脚本](src/main/resources/seckill.lua)在一次执行内完成资格校验、库存预占和入队。客户端可用 `GET /voucher-order/requests/{id}` 查询处理结果，或在同一路径后加 `/events` 订阅 SSE。预约状态 `SUCCESS` 表示订单已落库，支付结果需另查订单。

## 缓存与消息

| 问题 | 处理方式 | 代码 |
| --- | --- | --- |
| 同一请求多次查店 | 依次查询请求内缓存、Caffeine、Memcached、Redis 和 MySQL，用版本校验阻止过期数据回填 | [CacheClient](src/main/java/com/citylens/utils/CacheClient.java) |
| 数据库直接更新后缓存过期 | Canal 消费行变更，触发相关缓存失效 | [CanalCacheConsumer](src/main/java/com/citylens/cache/CanalCacheConsumer.java) |
| 事务提交后消息投递失败 | 在业务事务中记录 Outbox，后台重投，消费端按事件去重 | [OutboxRelayServiceImpl](src/main/java/com/citylens/service/impl/OutboxRelayServiceImpl.java) |
| 浏览事件重放 | Kafka 消费端先按事件编号去重、聚合入库，再确认消费进度 | [KafkaBehaviorTransport](src/main/java/com/citylens/analytics/KafkaBehaviorTransport.java) |

[104 个业务接口与 2 个运行状态入口](docs/api.md)按功能分组，可直接跳转到源码。访问网页代理时路径加 `/api`，直连 Java 服务时使用原路径。登录请求返回的令牌放在 `authorization` 请求头中。

[前后端接口对照表](docs/frontend-coverage.md)列出用户前台和管理后台直接使用的 93 个接口，标出替代路径、渠道回调和仅由服务端使用的接口。

## 构建与测试

使用 JDK 21、Maven 3.9 和 Node.js 18+。前端依赖在本地提供，无需先执行 `npm install`。

```bash
mvn clean package
npm --prefix frontend run check
npm --prefix frontend test
node dev/check-frontend-api.mjs
```

默认 Maven 构建执行 Checkstyle 和独立测试。集成测试会清理专用库中的测试数据，使用单独的 [Compose 测试环境](dev/docker-compose.test.yml) 运行。

```bash
docker compose --env-file .env -f dev/docker-compose.test.yml run --rm test
docker compose --env-file .env -f dev/docker-compose.test.yml down
```

[抢券并发压测与消息核对](docs/seckill-load.md)覆盖 6 个场景，最高 512 个并发客户端、单轮 10,000 个合成账号。按订单号核对 Redis 受理记录、MySQL 库存、RocketMQ 履约与 Kafka 行为事件，并验证重复投递和短时服务暂停后的恢复。压测需单独启动，不影响常规回归测试。

[RocketMQ 集成测试](src/test/java/com/citylens/messaging/RocketMqIntegrationTest.java)使用实际的业务和延时主题，检查重复消费、投递恢复、到期关单和抢购履约。其中 `orderAndPaymentTravelThroughRocketMqThenKafka` 在同一笔订单上核对 RocketMQ 消费回执、Kafka 发送确认及最终的下单与模拟付款记录。[Kafka 集成测试](src/test/java/com/citylens/analytics/KafkaBehaviorIntegrationTest.java)还核对重放消息的分区位点、统计去重和异常隔离。

可从[端到端交易测试](src/test/java/com/citylens/JourneyIntegrationTest.java)、[库存与重复提交测试](src/test/java/com/citylens/reliability/ReliabilityIntegrationTest.java)和[消息消费测试](src/test/java/com/citylens/messaging/MessagingIntegrationTest.java)查看具体断言。

地图使用 [Leaflet 1.9.4](frontend/vendor/leaflet/LICENSE)，底图来自 [OpenFreeMap](https://openfreemap.org/) 和 [OpenStreetMap 贡献者](https://www.openstreetmap.org/copyright)，数据采用 [OpenMapTiles](https://openmaptiles.org/) 的图层结构。

前端使用 [Vue](frontend/vendor/vue.LICENSE.txt) 和 [Element UI 图标](frontend/vendor/element-ui.LICENSE.txt)。专题和登录页标题使用本地的 [Noto Serif SC](https://github.com/google/fonts/tree/main/ofl/notoserifsc) 字体子集，按 [SIL Open Font License](frontend/vendor/NotoSerifSC-OFL.txt) 分发。
