<div align="center">
<a id="citylens-agent"></a>
<picture>
  <source media="(max-width: 650px)" srcset="../docs/readme/agent-guide-mobile.svg">
  <img src="../docs/readme/agent-guide.svg" width="100%" alt="CityLens Agent · 问问觅城。在对话里找店、比较优惠、核对笔记。">
</picture>
</div>

<div align="center">

**[项目首页](../README.md)** · **[对话示例](#tour)** · **[接口源码](#protocol)** · **[验证排错](#checks)**

</div>

**CityLens Agent** 是觅城里的对话助手。告诉它预算、到店时间和用餐偏好，它会按条件列出门店。你可以接着问「第二家在哪里？」或「哪家用券更省？」等待回答时，可以查看[处理进度](#等待时能看到什么)。

<p align="center">
  <a href="../docs/readme/agent-search-mobile.png"><img src="../docs/readme/agent-search-mobile.png" width="32%" alt="按评分和预算找店，返回三家门店的评分、人均和地址。"></a>
  <a href="../docs/readme/agent-map-mobile.png"><img src="../docs/readme/agent-map-mobile.png" width="32%" alt="追问第二家在哪里，地图高亮青瓦寿司屋。"></a>
  <a href="../docs/readme/agent-notes-mobile.png"><img src="../docs/readme/agent-notes-mobile.png" width="32%" alt="核对薄荷舟清汤火锅的包厢笔记，已复核的片段显示店内有独立包厢。"></a>
</p>

从左到右依次是按条件找店、追问位置和核对笔记原文。点击图片可放大，也可以[查看桌面端演示](../README.md#agent-demo)。截图时未配置模型密钥。第三张图使用模拟笔记展示引用样式，首次启动时还没有获准引用的站内笔记。

[笔记授权](#permission) · [普通券确认](#checkout) · [模型选择](#models) · [保留数据升级](../README.md#upgrade)

<a id="start"></a>

## 启动与登录

准备好 Git、Node.js 18 或更高版本、已启动的 Docker 和 Compose v2。可用[主分支源码压缩包](https://github.com/miguelitomorales892-arch/citylens/archive/refs/heads/main.zip)跳过 Git。下文命令均从含 `pom.xml` 的仓库根目录执行，只有离线测试需要切换到 `agent` 目录。

```bash
node dev/start.mjs
```

[启动脚本](../dev/start.mjs)会[初始化本地配置](../dev/init-env.mjs)，然后按 [Compose 配置](../dev/docker-compose.yml)启动整套应用。首次运行需要下载镜像、Maven 和 Python 依赖。**不填模型密钥也能使用**，本地规则负责理解支持的问法，Milvus 保存示例笔记的本地向量。示例索引和[作者授权的站内笔记](#notes)相互独立。新环境没有获准引用的站内笔记。

<details>
<summary><strong>检查助手模式与示例索引</strong></summary>

启动输出会分别显示 Java 状态、助手模式、向量来源和索引状态。两个密钥文件都为空时，预期看到 `fixed`、`local` 和最终的「示例索引 ready」。若脚本报告整套服务尚未就绪，容器会保留。先按[排错步骤](#checks)确认具体服务，无需删除数据重新安装。

</details>

1. 打开[首页](http://127.0.0.1:8080/)。如果 Java 还在启动，等[健康检查](http://127.0.0.1:8081/actuator/health)返回 `UP` 再刷新。端口已修改时以本地配置为准。
2. 到[登录页](http://127.0.0.1:8080/login.html)，输入符合手机号格式的测试号码，点击「获取验证码」。演示环境不发送短信。把下面命令里的 `TEST_PHONE` 换成刚才的测试号码，在本机读取验证码。
3. 在两分钟内完成登录，回到首页打开「问问觅城」。先问「看看有哪些店铺分类」。看到分类卡片后，就可以试下方的找店对话。

```bash
docker compose --env-file .env -f dev/docker-compose.yml exec -T redis redis-cli GET login:code:TEST_PHONE
```

[整站快速开始](../README.md#快速开始)还介绍了端口设置、依赖服务和启动检查。Java 服务会等助手所需的数据库表初始化完成后再启动，无需等待 Python 或 Milvus。登录、找店、领券和订单页面直接调用 Java 服务。即使助手暂时不可用，你仍可在这些页面完成操作。

<a id="tour"></a>

## 试一轮对话

**作者逐篇授权后，助手才能引用相应的笔记。** 领取或购买普通券时，你需要登录并在券卡上逐单确认。仅发送聊天消息不会授权、领券、建单或扣款。

先按预算和评分找店，再追问「第二家在哪里」，切到地图查看 2 号标记。想核对包厢等设施时，留意卡片上的证据来源和已核对的门店数。

这些问题不需要定位。「第一家」「第二家」始终指**当前列表**中的编号。筛选或翻页后，请对照新的卡片和地图。

| 在助手里输入或点击 | 可以核对什么 |
| --- | --- |
| 找美食，评分至少4.5，人均100以内 | 查看分类、最低评分和人均上限，核对卡片上的价格与评分 |
| 第二家在哪里 | 至少有两家结果时，根据当前编号查看店名和地址 |
| 人均可以到120 | 放宽预算，检查其他条件是否保留。也可以说「不限价格」 |
| 第一家有券吗 | 查看该店的在售券。接着问「现在能抢吗」或「我有券吗」 |
| 整单250元 | 把本次总账单和找店时的人均预算分开。只有规则完整、可核实的单张券才给出明确金额 |
| 点击「清空对话」，再问「美食，必须有包厢」 | 只返回有笔记明确支持这项要求的门店。缺少授权笔记时可能没有结果 |

### 按时间找店，决定放宽哪项条件

清空对话后试问「今晚九点还能吃饭，最好安静」。助手按门店登记的营业时段核对到店时间，再用笔记说明环境。换个场景可以问「明天上午十点在咖啡店办公」或「多人聚餐，必须有包厢」。登记时段无法保证当天接单，笔记也无法确认是否还有座位。

如果想保留预算，试问「美食，人均不能超过80元，距离必须在1公里内」，并按提示授权定位。这两项条件都已锁定。若愿意走远些，再说「取消距离锁定」。当基础筛选没有结果且时间足够时，助手会试查单独放宽距离能否找到店，保留人均上限。只有点击建议后，才会按新距离重新查询并核对其他要求。

### 在一页里比较两三家店

勾选 2～3 家门店旁的「对比」，点击「对比已选门店」，也可以直接说「对比第1家和第2家」。查看人均、评分和已授权定位下的直线距离。翻页或改条件后，按新列表重新选择。

| 想知道什么 | 可以怎样问 | 如何看结果 |
| --- | --- | --- |
| 聚餐花费 | 第一家和第三家，哪家更适合四人聚餐？ | 按人数与门店人均估算，桌位和包厢需另行确认 |
| 下午的环境 | 第一家和第三家，下午哪家更安静 | 按门店核对对应时段的笔记，留意评价有冲突或缺少依据的情况 |
| 同一笔账单能省多少 | 对比第1家和第2家，整单200元，哪家用券更省 | 按同一整单金额估算新购一张券后的支出。人数和人均不能代替账单，规则不足的店会标明无法估价 |

**查看优惠券时**，在售、当前抢券入口开放、本人已持有、这顿饭能使用，是四个不同的问题。入口开放仍可能抢不到。演示库里的六张普通券核准了购买条款，整单抵扣规则仍需到门店或券包核实。助手不会按猜测计算叠加优惠，也不会替你占库存。

**查看订单时**，先在[网站上领一张券](../README.md#试一次从探店到领券)，再点「查抢券进度」或「选择我的订单」。选定记录后可以问「刚才扣款了吗」。助手分别核对受理回执、建单结果、本站付款凭据和状态流水。领取免费券无需付款。新配置默认开启模拟付款，测试记录只能说明本地状态。若显示待核查，请保留回执，避免重复付款。

### 定位、偏好与个人信息

- **附近找店**需要先在「授权」中允许定位，再同意浏览器的定位请求。查询时坐标只交给本站 Java 做范围和距离计算。示例店铺集中在杭州，距离过远时可改问「不限距离」。普通分类、预算筛选和查单无需定位。
- **按我的偏好推荐**需要单独允许个性化，Java 可以参考你的品类兴趣。两项授权只对本次会话生效，都可单独撤销。开始全新查询时可点「清空对话」，这不会撤回笔记授权，也不会删除网站的订单或收藏。
- **本人记录**通过页面选择器查询。请勿在自由输入框粘贴手机号、验证码、登录令牌、付款信息或完整账单。Java 在每次查询和补查时校验身份及归属，订单诊断不交给外部模型。Python 服务凭据和浏览器登录令牌分别管理。

<a id="models"></a>

## 选择本地或在线能力

两项能力可以分别配置。请先按默认方式体验。若要调用在线服务，在仓库根目录运行 `node dev/init-env.mjs` 即可补齐空白密钥文件，已有文件会保留。首次运行 `node dev/start.mjs` 也会执行初始化。

| 仓库中的本地文件 | 文件为空时 | 填入有效密钥后 |
| --- | --- | --- |
| `secrets/deepseek.key` | `fixed`，按本地规则解析公开分类和找店条件 | `deepseek`，符合范围的问题可调用 DeepSeek，Java 仍负责实际查询与鉴权 |
| `secrets/bailian.key` | `local`，用 1024 维特征哈希生成示例快照的向量 | `bailian`，通过百炼编码示例快照，使用独立的 Milvus 集合 |

每个文件只放一行对应的密钥，不加变量名、引号或 `Bearer` 前缀。保留空白即可关闭对应在线能力。请勿提交、截图或公开分享这些文件和 `.env`。后者中的 `CITYLENS_AGENT_TOKEN` 由初始化脚本生成，供本站 Java 与 Python 相互调用，不能用模型密钥或数据库密码代替。

**在线调用可能产生费用。** 启用 DeepSeek 后，符合条件的公开问句可能发往模型。启用百炼后，首次建立示例集合会发送已核准的合成笔记片段。作者授权的站内笔记只在本机编码和检索。两者都不需要浏览器令牌、用户标识、定位坐标或订单记录。若希望完全在本地处理，保持两个密钥文件为空。

更换或清空密钥后，在仓库根目录重新运行 `node dev/start.mjs`，让助手重新读取配置。

[规划器](app/services/planner.py)和[向量服务](app/rag/embedding.py)在启动时分别读取密钥。模式名称只能说明选择了哪个提供方，无法证明密钥有效、额度充足或本次调用成功。模型超时、暂时不可用或输出与允许的条件不一致时，规划器会尝试本地解析。含糊或超出支持范围的问题可能要求补充条件。向量服务和规划器分别降级，能查分类不能证明笔记检索已经就绪。

<a id="notes"></a>

## 笔记依据从哪里来

| 数据来源 | 用在哪里 | 如何核对 |
| --- | --- | --- |
| 作者授权的站内笔记 | 默认找店、单店追问和多店对比。只有作者同意且仍然有效的版本可以展示 | 结果标注「依据作者授权的站内笔记」。Java 的来源版本为 `daily14`，索引版本为 `i14` |
| [合成笔记快照](../src/main/resources/agent/notes.json) | 启动校验、离线样例和检索测试 | 快照 `s6`，索引 `i6`。启动日志中的 `ready` 和 `app.rag.index verify` 只检查这份快照 |

**没有授权就没有可引用的站内片段。** 合成笔记不会补入日常查询。没有命中时，需要区分作者尚未授权、同步尚未完成、证据与时段不符和检索暂不可用。即使有引用，门店真实空位也要另行确认。

<a id="permission"></a>

### 试一次授权、引用和撤回

下面的练习会在本地演示库发布一篇笔记并修改其授权。只使用可公开的示例内容。仅查看现有授权可直接打开第 2 步的页面，不点击确认。

1. 在「发布探店笔记」选择雾屿山椒火锅，填写标题和简短中文正文，例如「工作日晚餐很安静。」。发布后，它尚未获得助手引用权限。
2. 打开「问问觅城」→「授权」或「已授权」→「笔记授权」。选择本人笔记，点「查看正文并授权」，逐字核对后再点「确认授权这篇笔记」。**本站其他用户找店时也可能看到正文片段。** 暂不支持含联系方式、指令或不符合[内容检查](../src/main/java/com/citylens/agent/notes/NoteChange.java)的笔记。
3. 等待后台同步后，问「浮灯里美食」。按当前编号追问「第1家工作日晚餐安静吗」，将序号换成雾屿山椒火锅的实际编号。对照门店、时段和引用原文。新环境默认每轮最多处理四篇，两轮间隔约 30 秒，积压或资源不足时可能更久。
4. 回到同一页点「撤回授权」，重新提问，确认新结果不再引用这一篇。清空对话只影响对话内授权，无法代替撤回。正文或关联门店变化后，旧授权不能用于新版内容，需撤回后重新核准。

### 从作者授权到展示

1. [授权服务](../src/main/java/com/citylens/agent/notes/NotePermissionService.java)核对作者与当前版本，写入[笔记专表](deploy/note-sync.sql)。[同步任务](../src/main/java/com/citylens/agent/notes/NoteSyncJob.java)分批处理变更，用独立 Kafka 主题 `citylens.agent.note.v1` 投递事件。磁盘空间不足或近期业务请求过慢时，本轮可以暂停。
2. [增量索引](app/consumers/note_index.py)在 `agent-note-index` 卷的 SQLite 数据库中维护获准片段及版本。[本地向量](app/consumers/vectors.py)写入独立的 Milvus 集合 `citylens_notes_daily_delta14_i14`。即使填写了百炼密钥，授权正文也不交给外部模型。
3. Java 限定门店范围、检索短语与剩余时间。Python 按店合并关键词和向量的[召回排名](app/graph/notes.py)，向量不可用时只在同一来源内尝试关键词检索。片段相似也可能表达相反结论，例如「没有包厢」。
4. [Java 回读原文](../src/main/java/com/citylens/agent/notes/NoteRegistry.java)核对门店、作者权限和当前版本，再[判断证据](../src/main/java/com/citylens/agent/notes/NoteReview.java)。撤回后，即使旧索引尚未清完，再次读取旧轮次时也要复核。「必须」只接受明确支持的门店，「最好」表达偏好。

<a id="checkout"></a>

## 普通券确认与交易

新生成的本地配置开启模拟支付。支持的[六张示例券](../src/main/java/com/citylens/agent/tools/VoucherRules.java)包括免费的小食立减券、咖啡尝鲜券，以及付费的双人火锅抵用券、午后茶点券、欢唱两小时、面包分享券。编号、门店、标题、副标题、售价、面额或规则变动后，助手不再按原报价提供确认入口。限时券仍须在网站活动页操作。

1. **核对。** 问「浮灯里美食」，找到雾屿山椒火锅，按实际编号追问「第1家有券吗」。点「核对免费领取」或「核对购买」，核对[确认卡](../frontend/scripts/agent/checkout.js)上的店名、券名、副标题、价格、面额、规则和截止时间。[草稿](deploy/checkout.sql)有效期两分钟，不占库存、不建单。仅查看可在这里返回。
2. **确认。** 点击「确认免费领取」或「确认创建待支付订单」后，[Java](../src/main/java/com/citylens/agent/checkout/CheckoutService.java)复核本人登录、列表版本和最新条款，再交给[订单服务](../src/main/java/com/citylens/service/impl/VoucherOrderServiceImpl.java)。这一步会写入本地订单。免费券无需付款，付费券要在「我的订单」另行模拟付款。已有订单按当前状态展示。
3. **核实结果。** 提交后断网时，点「查询本次结果」按原键回查。若已退出或重新登录，到「我的订单」核对。页面不会自动重发确认。取消订单后如需重新购买，请重新选券。

确认卡只在[模拟支付且未启用沙箱和外部渠道](../src/main/java/com/citylens/agent/checkout/CheckoutPolicy.java)时对当前登录用户开放。已有 `.env` 不会被覆盖。需要开启时按[保留数据升级](../README.md#upgrade)调整后重新运行 `node dev/start.mjs`。

<a id="protocol"></a>

## 接口与源码

[默认的 Docker Compose 配置](../dev/docker-compose.yml)为 Java 服务启用笔记授权、同步、检索和普通券确认，为 Python 服务启用本地索引。以下是排查配置时可对照的容器环境变量。它们由 Compose 写入容器，直接在 `.env` 添加同名项不会覆盖固定值。

| 功能 | Java | Python |
| --- | --- | --- |
| 作者逐篇授权 | `CITYLENS_AGENT_NOTEDAILYENABLED=true` | `CITYLENS_NOTE_DAILY=true` |
| 同步当前有效版本 | `CITYLENS_AGENT_NOTESYNCENABLED=true` | `CITYLENS_NOTE_SYNC=true` |
| 查询授权索引 | `CITYLENS_AGENT_NOTEDELTAENABLED=true` | `CITYLENS_NOTE_DELTA=true` |
| 允许普通券免费领取与付费建单 | `CITYLENS_AGENT_CHECKOUTDAILYENABLED=true`、`CITYLENS_AGENT_CHECKOUTMODE=paid` | 交易只由 Java 处理 |

一次找店请求沿下面的路径执行。查券、查单和部分明确的追问由 Java 直接处理，无需经过完整流程。

```mermaid
sequenceDiagram
    participant UI as 首页助手
    participant J as Java
    participant R as Redis
    participant P as Python
    participant V as Milvus
    UI->>J: POST /api/agent/turns
    J->>R: 核对登录、轮次、会话版本与授权
    opt 需解析公开找店条件
        J->>P: POST /v2/agent/plan
        P-->>J: 条件变更或澄清请求
    end
    J->>J: 合并条件并查询门店和券
    opt 需要核对笔记
        J->>P: POST /v2/agent/retrieve
        P->>V: 按门店检索候选向量
        P-->>J: 片段编号、版本与核验进度
        J->>J: 按当前授权和版本回查原文
    end
    J->>R: 核对会话并提交轮次结果
    J-->>UI: 返回状态、文案及卡片
```

<a id="web-api"></a>

### 浏览器与 Java

[助手的 8 个站内接口](../docs/api.md#对话助手)均要求登录，包含 3 个对话接口、2 个[笔记授权接口](../src/main/java/com/citylens/controller/AgentNoteController.java)和 3 个[普通券接口](../src/main/java/com/citylens/controller/AgentCheckoutController.java)。网页经 Nginx 使用 `/api` 前缀，Java 控制器路径不含该前缀。浏览器用网站的 `Authorization` 请求头传当前登录令牌，不持有 Python 凭据。

| 方法与站内路径 | 用途 |
| --- | --- |
| `POST /api/agent/turns` | 提交一个问题或一个结构化动作，例如允许定位、选择订单或清空会话 |
| `GET /api/agent/turns/{clientTurnId}` | 仅补查本人这轮的进度或最新结果。网络超时后优先补查，避免重复提交 |
| `GET /api/agent/turns/{clientTurnId}/events` | 在登录会话内订阅已有轮次。仅发送本次实际执行的阶段和可选候选店数量 |
| `GET /api/agent/notes` | 每页最多 8 篇本人笔记。下一页传上页末项的 `id` 作为 `before` |
| `POST /api/agent/notes` | 仅提交所选笔记的 `id`、原样返回的 `version` 和 `action`（`grant` 或 `revoke`）。版本冲突时刷新后重新核对 |
| `POST /api/agent/checkout/draft` | 根据本人当前列表中选定的普通券生成确认草稿 |
| `POST /api/agent/checkout/confirm` | 本人确认后提交草稿，核对是否已有订单。该请求不会发起支付 |
| `POST /api/agent/checkout/result` | 用本人草稿编号和原幂等键只读补查本次结果与当前订单状态 |

### 等待时能看到什么

试问「美食，必须有包厢」。一秒内完成时直接看答案。如果还在等待，[页面](../frontend/scripts/agent/progress.js)用带鉴权头的 fetch 订阅一次，可能显示「正在识别找店条件…」或「正在核对 9 家候选门店的笔记…」。9 只是示例，候选数量不代表已有包厢，更不代表实时空位。网络断流时继续等原回答。仅当提交结果不明或仍在处理时自动补查最多两次，之后可手动查看。

[Java](../src/main/java/com/citylens/agent/orchestration/TurnProgress.java)只保留最新进度，每用户一条、每个 JVM 最多四条，沿用八秒轮次期限。进度流只在处理原问题的实例上可用。[只读校验](../src/main/resources/agent/progress.lua)在订阅和发送前核对登录、轮次、会话与授权。SSE 的事件名为 `progress`，数据只含 `clientTurnId`、递增的 `sequence`、`stage` 和可选的 `count`。结束信号不携带答案。退出、清空、撤权或换号会关闭旧流。

将[前端配置](../frontend/assets/agent/config.json)的 `progress` 改为 `false` 后刷新页面，可停止发起订阅。要在服务端停用，在本机 `.env` 中设 `CITYLENS_AGENT_PROGRESS_ENABLED=false` 并重建 Java 容器。新订阅返回 204，原提问和本人回查继续可用。错过轮次或跨会话返回 404，超额返回 429。无需更换模型或修改业务表。

例如，下面是[前端](../frontend/scripts/agent/guide.js)为首轮提问构造请求体的简化写法。每次新提问生成新的轮次编号。

```js
const bytes = crypto.getRandomValues(new Uint8Array(16))
const suffix = Array.from(bytes, n => n.toString(16).padStart(2, "0")).join("")
const body = {
  clientTurnId: Date.now() + "-" + suffix,
  message: "找美食，评分至少4.5，人均100以内"
}
```

- [请求体](../src/main/java/com/citylens/agent/dto/TurnRequest.java)使用 UTF-8 JSON，最多 8192 字节，`message` 与 `action` 只能选其一。续问带回上一轮的 `sessionId` 和 `expectedVersion`，后者取上一轮的 `data.version`。按序号追问时带回当前 `listVersion`，防止页面上的旧编号指向另一家店。
- [响应](../src/main/java/com/citylens/agent/dto/TurnReply.java)先看外层 `success`。成功时再看 `data.executionState`，可能为 `processing`、`completed` 或 `expired`。即使轮次已完成，`data.status` 仍可为 `clarify`、`partial`、`empty`、`refused` 或 `unavailable`。请结合 `text` 和卡片判断实际结果。
- [Redis 轮次脚本](../src/main/resources/agent/turn.lua)负责去重、版本校验和过期处理。回查会重验当前权限与记录，清空后迟到的旧结果不能恢复已清除的会话。前端断线时不会自动重发原问题。

### Java 与 Python

内部协议使用独立的服务令牌和 `Authorization: Bearer` 认证。请求携带关联编号，规划和检索请求还带有剩余时间预算。Python 不直连业务数据库，也不接收浏览器指定的任意工具调用。产品版本、Python 包版本和内部协议 v2 各自独立编号。

| 从哪里读 | 重点 |
| --- | --- |
| [Java 控制器](../src/main/java/com/citylens/controller/AgentTurnController.java) → [业务编排](../src/main/java/com/citylens/agent/orchestration/AgentTurnService.java) | 核验输入和轮次，优先处理本人订单与明确的页面动作，再决定是否请求 Python |
| [公开问句校验](../src/main/java/com/citylens/agent/security/DiscoveryQuestion.java) → [规划器](app/services/planner.py) | `POST /v2/agent/plan` 提取允许的条件变更。LangGraph 负责校验与澄清，未修改的筛选项由 Java 保留 |
| [门店会话](../src/main/java/com/citylens/agent/orchestration/ShopConversation.java) → [优惠券规则](../src/main/java/com/citylens/agent/tools/VoucherRules.java) | 处理翻页、门店指代和账单金额，区分限时券入口与实际用券条件 |
| [条件调整](../src/main/java/com/citylens/agent/orchestration/SearchAlternatives.java) · [场景与时间](../src/main/java/com/citylens/agent/orchestration/VisitPlan.java) · [多店对比](../src/main/java/com/citylens/agent/orchestration/ShopComparison.java) | 沿用对话接口，由 Java 核对筛选条件、名单版本和各店可比的数据 |
| [订单诊断](../src/main/java/com/citylens/agent/diagnosis/OrderDiagnosis.java) → [付款与流水核对](../src/main/java/com/citylens/agent/diagnosis/OrderEvidence.java) | 核验本人记录，区分受理、订单及本地付款证据 |
| [内部路由](app/api/v2/routes.py) → [检索服务](app/rag/service.py) | `POST /v2/agent/retrieve` 返回片段引用。合成快照测试可用 `POST /v2/agent/evidence` 核对匿名编号，作者授权的笔记不走这一步 |
| [增量接收](app/consumers/note_index.py) | 内部 `POST /v2/agent/index-notes` 只接收由 Java 核对过的授权片段或删除指令。该路由不向浏览器开放，也不列入下方 OpenAPI 文件 |
| [协议定义](app/schemas/protocol.py) · [OpenAPI 文件](app/api/v2/openapi.json) | 核对字段、枚举、范围和响应关联。文档中的测试样例模式不用于日常问答 |

<a id="checks"></a>

## 验证与排错

### 分开检查服务、索引和实际问答

在仓库根目录执行下面三条命令。最后一条命令只校验当前提供方的合成快照集合，不重建索引，也不调用向量模型。

```bash
docker compose --env-file .env -f dev/docker-compose.yml ps -a
docker compose --env-file .env -f dev/docker-compose.yml logs --tail=80 agent milvus
docker compose --env-file .env -f dev/docker-compose.yml exec -T agent python -B -m app.rag.index verify
```

1. 在默认部署中，`agent` 健康表示服务已配置内部令牌且规划器已加载。先问分类，确认登录、Java 和 Python 连通。
2. 在 `agent` 日志里找 `notes.index` 事件。启动脚本从内部 `/health` 的 `X-CityLens-Index` 和 `X-CityLens-Provider` 响应头读取索引状态及向量来源。等后台初始化完成后再执行 `verify`，查看 `passed`、`provider`、`collection`、`snapshotVersion` 和 `indexVersion`。核对的集合必须与当前提供方、快照和索引版本对应。
3. 用[逐篇授权练习](#permission)验证授权、引用与撤回，再[核对普通券](#checkout)。仅检查确认卡时，在点击最终确认前返回，核对「我的订单」没有新增订单。

| 现象 | 优先核对 |
| --- | --- |
| 首页没有助手入口 | 确认访问首页，检查浏览器能否读取[入口开关](../frontend/assets/agent/config.json)，并确认浏览器支持原生对话框 |
| 提示需要登录，或返回 401 | 先在网站重新核实登录状态。浏览器使用网站令牌，Java 与 Python 使用独立的服务令牌 |
| 返回 409 或提示会话变化 | 关闭重复标签页，核对浏览器与服务器时间，重新获取当前列表或开始新对话 |
| 返回 429 | 稍等后再查，避免连续点击。查单同时受本人额度和助手并发限制 |
| 分类可用，笔记缺少依据 | 核对是否授权了当前版本、门店和时段是否匹配。再查 Java 日志中的 `Note sync deferred`、Kafka 主题和 `agent-note-index` 卷。若控制行此前已暂停，升级不会自动恢复 |
| 没有笔记授权入口 | 核实已登录，检查 `GET /api/agent/notes`、一次性服务 `agent-schema` 的退出状态和数据库日志 |
| 普通券没有确认按钮 | 排除限时券、已修改条款的券和仅作对比的报价，检查模拟支付设置及当前登录，在最新门店列表重新查券 |
| 轮次提示暂不可用，或返回 503 | 先看 `java` 和 `agent` 日志。若响应含 `X-Agent-Incident-Id`，用该编号在 Java 日志中定位 `AgentTurnFailure`，无需分享问题原文或登录凭据 |
| 索引状态为 `failed` | 先查 `notes.index` 事件、Milvus 健康和快照版本。若配置百炼，还要核对权限及额度。修复后重新运行 `node dev/start.mjs`。若已有集合校验失败，请保留现场，避免反复调用付费接口或删除数据卷 |
| 填写密钥后仍走本地路径 | 检查对应文件是否仅一行、服务是否已重新创建，再看规划或检索日志中的降级原因。请勿打印密钥或公开整份环境配置 |

### 离线测试

准备 Python 3.12 和 uv。首次同步依赖可能需要联网，测试本身使用本地样例与模拟服务。

```bash
cd agent
uv sync --locked --python 3.12 --no-default-groups --group test
uv run --no-sync python -B -m pytest -q -p no:cacheprovider tests/contract tests/model tests/cases/test_samples.py
```

[启动测试](tests/model/test_startup.py)验证密钥选择、集合隔离、初始化重试和失败回退。[规划测试](tests/model/test_category.py)覆盖输入限制、超时和本地回退。[笔记测试](tests/model/test_notes.py)覆盖引用范围、集合复用与降级。[并发测试](tests/model/test_rag_capacity.py)检查请求合并、缓存、超时和资源释放。HTTP 回放需另启模拟服务，不在上面的命令中。真实 Milvus 接入可按前面的三步核对。[Java 与前端测试](../README.md#构建与测试)从仓库根目录运行。上述检查不提供持续高负载下的容量结论。

按功能可分别阅读[场景与条件解析](tests/model/test_discovery_v12.py)、[条件调整交互](tests/ui/choices.test.mjs)、[多店对比](tests/ui/compare.test.mjs)、[笔记授权交互](tests/ui/notes.test.mjs)、[增量索引](tests/model/test_note_delta.py)和[普通券确认交互](tests/ui/checkout.test.mjs)的测试用例。

<div align="center">

[返回顶部](#citylens-agent)　·　[整站快速开始](../README.md#快速开始)　·　[接口索引](../docs/api.md)

</div>
