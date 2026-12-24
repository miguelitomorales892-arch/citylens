# 觅城前后端接口对照

[项目首页](../README.md) · [后端接口定义](api.md) · [用户前台](../frontend/index.html) · [管理后台](../frontend/admin.html)

按 HTTP 方法和路径去重，覆盖 112 条业务路由及 2 个运行状态入口。点击“页面直连”可打开对应的前端源文件。一个接口在多个页面复用时只列一次。

| 页面直连 | 仅后端 | 替代路径 | 渠道回调 | 后台观察 | 运行状态 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 101 | 1 | 4 | 1 | 5 | 2 |

页面直连包括登录、授权或开启支付渠道后才会发起的请求。替代路径表示同一需求由另一接口处理。门店维护、发券与运营操作在[独立管理后台](../README.md#管理后台)中完成，仅对平台管理员开放。后台观察接口默认关闭，网页不提供观察入口。

## 核对方法

- 表中为服务端路径。[请求封装](../frontend/scripts/api.js) 添加 `/api` 前缀，将登录令牌放在 `authorization` 头中。普通响应读取 `success`、`data`、`errorMsg` 及可选的 `total`，事件流按 SSE 逐帧读取。
- 店铺人均消费以元计，评分以十分之一分计。定位的 `x` 是经度，`y` 是纬度，分类检索带坐标时限 5 公里。券和订单金额以分计。超出 JavaScript 安全整数范围的编号保留为十进制字符串。
- 在项目根目录运行 `node dev/check-frontend-api.mjs` 比对 Java 路由、运行配置、两份接口表及网页请求的方法和路径。检查只读文件，不启动服务或访问外网。参数、字段、权限和页面入口需结合源码复核，静态匹配无法证明真实支付、消息推送等外部依赖已完成联调。

## 登录与个人资料

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| POST | `/user/code` | [页面直连](../frontend/scripts/verification-form.js) | 手机号登录用查询参数 `phone` 申请验证码。 |
| POST | `/user/login` | [页面直连](../frontend/scripts/verification-form.js) | 提交 `phone` 和 `code`，登录成功后保存令牌。 |
| POST | `/user/logout` | [页面直连](../frontend/scripts/app.js) | 携带当前令牌退出，清理订单和消息会话。 |
| GET | `/admin/session` | [页面直连](../frontend/scripts/admin-access.js) | 后台校验当前会话，核验通过才加载管理界面。 |
| GET | `/user/me` | [页面直连](../frontend/scripts/app.js) | 页面启动时读取当前用户，供导航和登录判断使用。 |
| GET | `/user/info/{id}` | [页面直连](../frontend/scripts/profile.js) | 作者简介仅返回 `userId`、`city`、`introduce`。无资料时隐藏该区块。 |
| GET | `/user/{id}` | [页面直连](../frontend/scripts/app.js) | 作者主页读取 `id`、`nickName` 和 `icon`。 |
| POST | `/user/sign` | [页面直连](../frontend/scripts/profile.js) | 本人签到，成功后重新读取连续天数。 |
| GET | `/user/sign/count` | [页面直连](../frontend/scripts/profile.js) | 返回当月截至今天的连续签到天数。 |
| POST | `/user/email/code` | [页面直连](../frontend/scripts/verification-form.js) | 提交 `email` 和 `purpose`，登录用 `LOGIN`，绑定用 `BIND`。 |
| POST | `/user/email/bind` | [页面直连](../frontend/scripts/verification-form.js) | 已登录用户提交 `email` 和 `code` 绑定邮箱。 |
| GET | `/user/email/bound` | [页面直连](../frontend/scripts/app.js) | 本人资料页用布尔值判断是否已绑定。 |
| POST | `/user/email/login` | [页面直连](../frontend/scripts/verification-form.js) | 提交 `email` 和 `code`，复用登录令牌处理。 |

## 店铺探索

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| GET | `/shop-type/list` | [页面直连](../frontend/scripts/app.js) | 店铺分类使用 `id` 与 `name`。 |
| GET | `/shop/{id}` | [页面直连](../frontend/scripts/app.js) | 打开门店详情，记录进店访问。 |
| GET | `/shop/search` | [页面直连](../frontend/scripts/shop-explorer.js) | 按 `typeId`、`keyword`、`area`、`maxPrice`、`minScore`、`hasVoucher` 和 `sort` 筛选，用 `page`、`size` 翻页。距离排序另传 `x` 和 `y`。 |
| GET | `/shop/catalog` | [页面直连](../frontend/scripts/shop-explorer.js) | 找店列表与[地图](../frontend/scripts/shop-map.js)共用筛选和分页，全部分类按 `keyword`、`page`、`size` 和 `sort` 查店铺，读列表与 `total`。发布页也用此接口选店。 |
| GET | `/shop/batch` | [页面直连](../frontend/scripts/admin-catalog.js) | [首页、笔记及发布页](../frontend/scripts/app.js)读取关联门店，后台读取待编辑门店或发券目标，均不产生访问记录。 |
| GET | `/shop/areas` | [页面直连](../frontend/scripts/shop-explorer.js) | 商圈筛选项来自字符串数组。 |
| POST | `/shop` | [页面直连](../frontend/scripts/admin-catalog.js) | 管理员新增门店，销量、评价数和评分由服务端初始化。 |
| PUT | `/shop` | [页面直连](../frontend/scripts/admin-catalog.js) | 管理员提交门店编号和修改过的字段。 |
| GET | `/shop/of/type` | 替代路径 | 分类和附近筛选使用 `/shop/search`。 |
| GET | `/shop/of/name` | 替代路径 | 按店名查找使用 `/shop/catalog` 或 `/shop/search`。 |
| GET | `/shop/hot-ranking` | [页面直连](../frontend/scripts/discovery.js) | 热榜按 5 或 60 分钟设置 `windowMinutes`，`limit` 为 6，显示 `heat`，按 `shop_id` 跳转。 |
| GET | `/shop/recommendations` | [页面直连](../frontend/scripts/shop-recommendations.js) | 传 `limit`，允许定位后附 `x`、`y`。保留服务端顺序，展示 `reason` 和可选的 `distance_m`。 |
| GET | `/user/interests` | [页面直连](../frontend/scripts/profile.js) | 本人兴趣列表按 `interests` 中的 `type_id`、`score`、`actions` 展示。 |
| POST | `/user/interests/rebuild` | [页面直连](../frontend/scripts/profile.js) | 主动重算本人兴趣，按同一结构更新列表。 |

## 探店社区

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| POST | `/blog` | [页面直连](../frontend/scripts/app.js) | 提交 `shopId`、`title`、`content` 和逗号连接的 `images`，按返回的笔记编号打开详情。 |
| PUT | `/blog/like/{id}` | 替代路径 | 页面使用下方显式指定目标状态的接口，避免重复请求反转点赞状态。 |
| PUT | `/blog/like/{id}/state` | [页面直连](../frontend/scripts/discovery.js) | 查询参数 `liked` 表示目标状态，随后读取详情核对 `isLike` 和 `liked`。 |
| GET | `/blog/of/me` | [页面直连](../frontend/scripts/app.js) | 本人笔记按 `current` 翻页，每页 10 条。 |
| GET | `/blog/hot` | [页面直连](../frontend/scripts/app.js) | 热门笔记按 `current` 翻页，每页 10 条。 |
| GET | `/blog/of/shop` | [页面直连](../frontend/scripts/app.js) | 店内笔记传 `shopId` 与 `current`，每页 5 条，另有 `total`。 |
| GET | `/blog/search` | [页面直连](../frontend/scripts/app.js) | 搜索范围限单店，传 `shopId`、2 至 40 字的 `keyword` 和 `current`，每页 5 条。 |
| GET | `/blog/{id}` | [页面直连](../frontend/scripts/app.js) | 笔记详情读取正文、图片、作者、店铺和点赞状态。 |
| GET | `/blog/likes/{id}` | [页面直连](../frontend/scripts/app.js) | 按笔记编号查看最早点赞的 5 位用户，返回用户摘要列表。 |
| GET | `/blog/of/user` | [页面直连](../frontend/scripts/app.js) | 作者笔记传 `id` 和 `current`，每页 10 条。 |
| GET | `/blog/of/follow` | [页面直连](../frontend/scripts/app.js) | 关注动态传 `lastId` 与 `offset`，以 `list`、`minTime` 和 `offset` 续页。 |
| POST | `/blog-comments` | [页面直连](../frontend/scripts/blog-comments.js) | 传 `blogId`、`answerId` 和 1 至 255 个字符的 `content`，根评论的 `answerId` 为 0。 |
| GET | `/blog-comments` | [页面直连](../frontend/scripts/blog-comments.js) | 按 `blogId`、`rootId` 和 `before` 读取根评论或回复，分别维护游标。 |
| PUT | `/blog-comments/{id}/like` | [页面直连](../frontend/scripts/blog-comments.js) | 传布尔查询参数 `active` 设置点赞状态。 |
| GET | `/blog-comments/hot` | [页面直连](../frontend/scripts/blog-comments.js) | 传 `blogId`，续页同时传 `before` 和 `heat`。楼内回复仍走时间排序。 |
| DELETE | `/blog-comments/{id}` | [页面直连](../frontend/scripts/blog-comments.js) | 本人确认后删除，保留回复关系。 |
| PUT | `/follow/{id}/{isFollow}` | [页面直连](../frontend/scripts/profile.js) | 目标用户和布尔关注状态都放入路径。 |
| GET | `/follow/or/not/{id}` | [页面直连](../frontend/scripts/profile.js) | 按目标用户编号读取关注状态，返回布尔值。 |
| GET | `/favorite/list` | [页面直连](../frontend/scripts/favorites.js) | 登录后查看本人的店铺或笔记收藏。传 `type=shop` 或 `type=blog`，默认每页 12 条，按最近收藏排序，返回 `data` 和 `total`。 |
| GET | `/favorite/status` | [页面直连](../frontend/scripts/favorites.js) | 按类型合并卡片状态查询，`ids` 最多 100 个逗号分隔的编号，返回已收藏编号。 |
| PUT | `/favorite/{type}/{id}` | [页面直连](../frontend/scripts/favorites.js) | `saved=true` 收藏，`saved=false` 取消。账号由当前令牌确定，重复请求不会改变排序。 |
| GET | `/follow/common/{id}` | [页面直连](../frontend/scripts/profile.js) | 作者主页展开共同关注，按返回的用户编号跳转。 |
| POST | `/upload/blog` | [页面直连](../frontend/scripts/app.js) | 以 `multipart/form-data` 提交 `file`，将返回路径加入草稿。最多 9 张，每张不超过 5 MB。 |
| GET | `/upload/blog/delete` | 替代路径 | 删除草稿图片使用下方 DELETE 路由。 |
| DELETE | `/upload/blog` | [页面直连](../frontend/scripts/app.js) | 用查询参数 `name` 指定需移除的本人图片。 |
| GET | `/inbox/events` | [页面直连](../frontend/scripts/inbox-stream.js) | SSE 读取 `ready` 和 `inbox`，重连时用 `after` 传上次处理的编号。 |
| GET | `/inbox` | [页面直连](../frontend/scripts/inbox.js) | 传 `kind` 和 `before`，每页 20 条，根据 `available` 和 `target_id` 构造站内链接。 |
| GET | `/inbox/unread` | [页面直连](../frontend/scripts/inbox.js) | 读取当前账号全部分类的未读总数。 |
| PUT | `/inbox/{id}/read` | [页面直连](../frontend/scripts/inbox.js) | 用消息编号标记已读，成功后重查未读总数。 |

## 优惠券与订单

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| GET | `/voucher/manage/capabilities` | [页面直连](../frontend/scripts/admin-access.js) | 前台按 `can_create_voucher` 显示管理入口，限时券按 `server_time` 校时。 |
| POST | `/voucher/seckill` | [页面直连](../frontend/scripts/admin-catalog.js) | 管理员确认活动时间、金额和库存后发放限时券。 |
| POST | `/voucher` | [页面直连](../frontend/scripts/admin-catalog.js) | 管理员核对目标门店和金额后发放普通券。 |
| GET | `/voucher/list/batch` | [页面直连](../frontend/scripts/app.js) | 领券中心传本页 1–20 个门店编号 `ids`，按门店顺序取在售券。首页接近页尾时只取前 3 家的券。 |
| GET | `/voucher/list/{shopId}` | [页面直连](../frontend/scripts/app.js) | 根据 `type`、`orderable`、`stock`、`beginTime` 和 `endTime` 判断是否开放领取。 |
| GET | `/voucher-order/{id}/history` | [页面直连](../frontend/scripts/order-history.js) | 本人订单流水读取 `from_status`、`to_status`、`occurred_at`、`reason` 和 `business_ref`。 |
| GET | `/voucher-order/requests/{id}/events` | [页面直连](../frontend/scripts/reservation.js) | 通过 SSE 订阅 `reservation`，校验 `order_id` 和递增版本 `version`。 |
| GET | `/voucher-order/requests/{id}` | [页面直连](../frontend/scripts/reservation.js) | 首查和断线后补查 `state`，建单成功后刷新订单。 |
| GET | `/voucher-order/mine` | [页面直连](../frontend/scripts/app.js) | 传 `page`，读取 `total` 和每页 20 条订单。金额为 `pay_cents`，订单号为 `order_id`。 |
| GET | `/voucher-order/mine/vouchers` | [页面直连](../frontend/scripts/app.js) | 仅列出本人状态为 2 的可用券，分页与订单列表一致。 |
| POST | `/voucher-order/seckill/{id}` | [页面直连](../frontend/scripts/app.js) | 按券编号抢购，返回申请编号，后续查预约结果。 |
| POST | `/voucher-order/ordinary/{id}` | [页面直连](../frontend/scripts/app.js) | 按券编号领取普通券，返回订单编号。 |
| POST | `/voucher-order/{id}/pay/mock` | [页面直连](../frontend/scripts/app.js) | 有金额快照的待付订单在 `mock_enabled` 开启时提交 `expectedPayCents`（分）。按原订单写入模拟渠道流水，未核销时可按退款资格操作。 |
| POST | `/voucher-order/{id}/pay/simulate` | 仅后端 | 用 `scenario` 模拟支付异常，不向普通用户展示。 |
| GET | `/voucher-order/{id}` | [页面直连](../frontend/scripts/inbox.js) | 由消息查询本人订单，核对 `id`，展示 `status`。优先使用 `titleSnapshot` 与 `payValueSnapshot`，缺失时回退到 `voucherTitle` 与 `payValue`。 |
| GET | `/voucher-order/of/voucher/{id}` | [页面直连](../frontend/scripts/app.js) | 领券结果不确定时按券编号核对本人最近订单。 |
| POST | `/voucher-order/{id}/cancel` | [页面直连](../frontend/scripts/app.js) | 仅为待支付的普通券订单提供取消操作。 |
| POST | `/voucher-order/{id}/refund` | [页面直连](../frontend/scripts/voucher-actions.js) | 按 `refundable`、状态和金额判断可否发起或继续原退款。 |
| POST | `/voucher-order/{id}/credential` | [页面直连](../frontend/scripts/voucher-actions.js) | 可用券申请短期核销凭证，只在当前卡片临时显示。 |
| POST | `/voucher-order/redeem` | [页面直连](../frontend/scripts/voucher-actions.js) | 核销员提交 `shopId` 和凭证 `token`，后端校验店铺授权。 |
| GET | `/voucher-order/pay/sandbox/enabled` | [页面直连](../frontend/scripts/sandbox-payment.js) | 仅在开关返回 `true` 时展示待付款订单的沙箱操作。 |
| POST | `/voucher-order/{id}/pay/sandbox` | [页面直连](../frontend/scripts/sandbox-payment.js) | 按订单编号申请付款链接，核对沙箱网关后跳转。 |
| POST | `/voucher-order/{id}/pay/sandbox/query` | [页面直连](../frontend/scripts/sandbox-payment.js) | 主动查单后重读订单，避免用跳转结果判断付款成功。 |
| POST | `/voucher-order/pay/sandbox/notify` | 渠道回调 | 支付平台异步通知，服务端验签，浏览器不调用。 |

## 商户

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| GET | `/merchant/shops` | [页面直连](../frontend/scripts/merchant-dashboard.js) | 核销页与商户看板共用授权门店列表。获取当前账号有权限查看的门店，供商户报表选择。 |
| GET | `/merchant/dashboard` | [页面直连](../frontend/scripts/merchant-dashboard.js) | 传 `shopId`、`from` 和 `to`，依照 `status` 展示 `summary` 与 `trend`。 |

## 后台观察

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| GET | `/experience/capabilities` | 后台观察 | 关闭时仅返回 `enabled=false`。 |
| GET | `/experience/cache` | 后台观察 | 按 `shopId` 比较同一请求中两次读取的缓存行为。 |
| POST | `/experience/visits` | 后台观察 | 按 `shopId` 产生浏览事件，需同时启用分析采集。 |
| GET | `/experience/visits` | 后台观察 | 以 `eventIds` 查询事件回执，需同时启用分析采集。 |
| GET | `/experience/orders/{id}` | 后台观察 | 仅本人可查指定订单的后台任务进度。 |

## 运营与复核

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| GET | `/ops/activity` | [页面直连](../frontend/scripts/admin-ops.js) | 按 `shopId`、`from` 和 `to` 查活动统计。 |
| GET | `/ops/visitors` | [页面直连](../frontend/scripts/admin-ops.js) | 按 `shopId`、`end` 和 `days` 汇总访客。 |
| GET | `/ops/consistency` | [页面直连](../frontend/scripts/admin-ops.js) | 以 `kind`、`after`、`limit` 分批检查数据一致性。 |
| POST | `/ops/consistency` | [页面直连](../frontend/scripts/admin-ops.js) | 管理员确认后按本批范围重新核对并修复差异。 |
| GET | `/ops/seckill/tasks` | [页面直连](../frontend/scripts/admin-ops.js) | 查询待复核的抢购任务。 |
| GET | `/ops/seckill/dead-letters` | [页面直连](../frontend/scripts/admin-ops.js) | 查看抢购死信。 |
| GET | `/ops/outbox` | [页面直连](../frontend/scripts/admin-ops.js) | 按 `page`、`size`、`state` 查待投递业务事件。 |
| POST | `/ops/outbox/{id}/retry` | [页面直连](../frontend/scripts/admin-ops.js) | 重试指定业务事件。 |
| GET | `/ops/messages/failures` | [页面直连](../frontend/scripts/admin-ops.js) | 查看业务消息消费失败记录。 |
| GET | `/ops/analytics/outbox` | [页面直连](../frontend/scripts/admin-ops.js) | 查看待投递的分析事件。 |
| GET | `/ops/analytics/failures` | [页面直连](../frontend/scripts/admin-ops.js) | 查看分析事件的消费失败记录。 |
| POST | `/ops/analytics/outbox/{eventId}/retry` | [页面直连](../frontend/scripts/admin-ops.js) | 按事件编号重投分析事件。 |
| GET | `/ops/seckill/{id}/reconcile` | [页面直连](../frontend/scripts/admin-ops.js) | 核对指定券库存。 |
| POST | `/ops/seckill/{id}/publish` | [页面直连](../frontend/scripts/admin-ops.js) | 发布指定活动。 |
| POST | `/ops/seckill/{id}/recover` | [页面直连](../frontend/scripts/admin-ops.js) | 恢复指定活动。 |
| POST | `/ops/seckill/requests/{id}/retry` | [页面直连](../frontend/scripts/admin-ops.js) | 重试指定抢购申请。 |
| POST | `/ops/seckill/requests/{id}/fail` | [页面直连](../frontend/scripts/admin-ops.js) | 确认指定申请失败并补偿。 |

## 运行状态

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| GET | `/actuator/health` | 运行状态 | 基础健康检查，允许匿名读取。 |
| GET | `/actuator/prometheus` | 运行状态 | 监控采集，需要独立监控凭据或管理员会话。 |

## 对话助手

| 方法 | 路径 | 接入方式 | 页面行为或用途 |
| --- | --- | --- | --- |
| POST | `/agent/turns` | [页面直连](../frontend/scripts/agent/guide.js) | 登录后按场景找店、调整条件、按名单版本翻页或对比、查券、变更定位与偏好授权、清空对话、核对本人订单与抢券进度 |
| GET | `/agent/turns/{clientTurnId}` | [页面直连](../frontend/scripts/agent/guide.js) | 首页对话入口只读补查进度，断线不重发消息 |
| GET | `/agent/turns/{clientTurnId}/events` | [页面直连](../frontend/scripts/agent/progress.js) | 一秒后仍在等待时订阅，流不可用时等待原答复 |
| GET | `/agent/notes` | [页面直连](../frontend/scripts/agent/notes.js) | 在「授权」→「笔记授权」分页查看本人笔记及当前授权状态 |
| POST | `/agent/notes` | [页面直连](../frontend/scripts/agent/notes.js) | 预览正文后按版本逐篇授权，或撤回已授权笔记。清空对话不影响笔记授权 |
| POST | `/agent/checkout/draft` | [页面直连](../frontend/scripts/agent/checkout.js) | 点击普通券核对按钮后显示两分钟有效的确认卡，不占库存 |
| POST | `/agent/checkout/confirm` | [页面直连](../frontend/scripts/agent/checkout.js) | 本人明确点击才提交。免费券领取，付费券创建待支付订单，不自动支付 |
| POST | `/agent/checkout/result` | [页面直连](../frontend/scripts/agent/checkout.js) | 结果不明时只读回查，禁止自动重提 |
