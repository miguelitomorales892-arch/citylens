# 觅城 API 索引

[返回项目首页](../README.md)

CityLens 提供 112 个业务接口和 2 个运行状态入口，其中 [101 个由网页直接调用](frontend-coverage.md)。表中路径供 Java 服务直连使用，经过网页代理时加 `/api`。点击用途可跳到接口定义，查看请求参数与返回类型。Java 与 Python 的[内部调用](../agent/README.md#protocol)不计入此表。

登录后将原始令牌放在 `authorization` 请求头。门店授权只适用于店员业务。管理会话、门店与优惠券写入及全部 `/ops/` 请求均要求[平台管理员权限](../README.md#管理后台)。未登录返回 401，权限不足返回 403。浏览器请以字符串保存长整型订单号。

[登录与个人资料](#登录与个人资料) · [店铺探索](#店铺探索) · [探店社区](#探店社区) · [优惠券与订单](#优惠券与订单) · [商户与观察](#商户与观察) · [运营与复核](#运营与复核) · [运行状态](#运行状态) · [对话助手](#对话助手)

## 登录与个人资料

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| POST | `/user/code` | [申请手机验证码](../src/main/java/com/citylens/controller/UserController.java#L40) |
| POST | `/user/login` | [验证码登录](../src/main/java/com/citylens/controller/UserController.java#L51) |
| POST | `/user/logout` | [退出登录](../src/main/java/com/citylens/controller/UserController.java#L62) |
| GET | `/admin/session` | [核验管理员会话](../src/main/java/com/citylens/controller/AdminController.java#L14) |
| GET | `/user/me` | [当前登录用户](../src/main/java/com/citylens/controller/UserController.java#L67) |
| GET | `/user/info/{id}` | [个人资料](../src/main/java/com/citylens/controller/UserController.java#L74) |
| GET | `/user/{id}` | [用户公开信息](../src/main/java/com/citylens/controller/UserController.java#L79) |
| POST | `/user/sign` | [今日签到](../src/main/java/com/citylens/controller/UserController.java#L84) |
| GET | `/user/sign/count` | [当月连续签到天数](../src/main/java/com/citylens/controller/UserController.java#L89) |
| POST | `/user/email/code` | [申请邮箱验证码](../src/main/java/com/citylens/controller/EmailController.java#L22) |
| POST | `/user/email/bind` | [绑定邮箱](../src/main/java/com/citylens/controller/EmailController.java#L27) |
| GET | `/user/email/bound` | [查询绑定状态](../src/main/java/com/citylens/controller/EmailController.java#L32) |
| POST | `/user/email/login` | [邮箱验证码登录](../src/main/java/com/citylens/controller/EmailController.java#L37) |

## 店铺探索

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/shop-type/list` | [全部店铺分类](../src/main/java/com/citylens/controller/ShopTypeController.java#L22) |
| GET | `/shop/{id}` | [查看店铺并记录访问](../src/main/java/com/citylens/controller/ShopController.java#L57) |
| GET | `/shop/search` | [组合筛选与距离排序](../src/main/java/com/citylens/controller/ShopController.java#L91) |
| GET | `/shop/catalog` | [跨分类分页浏览](../src/main/java/com/citylens/controller/ShopController.java#L97) |
| GET | `/shop/batch` | [按 ID 批量查询](../src/main/java/com/citylens/controller/ShopController.java#L108) |
| GET | `/shop/areas` | [可用商圈](../src/main/java/com/citylens/controller/ShopController.java#L114) |
| POST | `/shop` | [创建店铺](../src/main/java/com/citylens/controller/ShopController.java#L125) |
| PUT | `/shop` | [更新店铺](../src/main/java/com/citylens/controller/ShopController.java#L136) |
| GET | `/shop/of/type` | [按分类与可选位置分页](../src/main/java/com/citylens/controller/ShopController.java#L159) |
| GET | `/shop/of/name` | [按名称检索](../src/main/java/com/citylens/controller/ShopController.java#L175) |
| GET | `/shop/hot-ranking` | [按时间窗口查询热度榜](../src/main/java/com/citylens/analytics/ShopHeatController.java#L18) |
| GET | `/shop/recommendations` | [获取店铺推荐，可选经纬度](../src/main/java/com/citylens/controller/RecommendationController.java#L18) |
| GET | `/user/interests` | [查看个人兴趣](../src/main/java/com/citylens/controller/InterestController.java#L17) |
| POST | `/user/interests/rebuild` | [重新计算个人兴趣](../src/main/java/com/citylens/controller/InterestController.java#L22) |

## 探店社区

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| POST | `/blog` | [发布探店笔记](../src/main/java/com/citylens/controller/BlogController.java#L29) |
| PUT | `/blog/like/{id}` | [切换点赞状态](../src/main/java/com/citylens/controller/BlogController.java#L34) |
| PUT | `/blog/like/{id}/state` | [指定点赞状态，适合请求重试](../src/main/java/com/citylens/controller/BlogController.java#L39) |
| GET | `/blog/of/me` | [我的笔记](../src/main/java/com/citylens/controller/BlogController.java#L44) |
| GET | `/blog/hot` | [热门笔记](../src/main/java/com/citylens/controller/BlogController.java#L49) |
| GET | `/blog/of/shop` | [店铺相关笔记](../src/main/java/com/citylens/controller/BlogController.java#L55) |
| GET | `/blog/search` | [按店铺和关键词检索笔记](../src/main/java/com/citylens/controller/BlogController.java#L63) |
| GET | `/blog/{id}` | [笔记详情](../src/main/java/com/citylens/controller/BlogController.java#L71) |
| GET | `/blog/likes/{id}` | [点赞用户](../src/main/java/com/citylens/controller/BlogController.java#L76) |
| GET | `/blog/of/user` | [指定用户的笔记](../src/main/java/com/citylens/controller/BlogController.java#L81) |
| GET | `/blog/of/follow` | [按时间游标读取关注动态](../src/main/java/com/citylens/controller/BlogController.java#L88) |
| POST | `/blog-comments` | [发表评论或回复](../src/main/java/com/citylens/controller/BlogCommentsController.java#L33) |
| GET | `/blog-comments` | [按楼层与游标查看评论](../src/main/java/com/citylens/controller/BlogCommentsController.java#L39) |
| PUT | `/blog-comments/{id}/like` | [设置评论点赞状态](../src/main/java/com/citylens/controller/BlogCommentsController.java#L48) |
| GET | `/blog-comments/hot` | [按热度查看评论](../src/main/java/com/citylens/controller/BlogCommentsController.java#L54) |
| DELETE | `/blog-comments/{id}` | [删除评论](../src/main/java/com/citylens/controller/BlogCommentsController.java#L62) |
| PUT | `/follow/{id}/{isFollow}` | [设置关注状态](../src/main/java/com/citylens/controller/FollowController.java#L25) |
| GET | `/follow/or/not/{id}` | [是否已关注](../src/main/java/com/citylens/controller/FollowController.java#L31) |
| GET | `/favorite/list` | [分页查看本人收藏的店铺或笔记](../src/main/java/com/citylens/controller/FavoriteController.java#L21) |
| GET | `/favorite/status` | [批量查询本人已收藏的编号](../src/main/java/com/citylens/controller/FavoriteController.java#L29) |
| PUT | `/favorite/{type}/{id}` | [设置店铺或笔记的收藏状态](../src/main/java/com/citylens/controller/FavoriteController.java#L34) |
| GET | `/follow/common/{id}` | [共同关注](../src/main/java/com/citylens/controller/FollowController.java#L36) |
| POST | `/upload/blog` | [上传笔记图片](../src/main/java/com/citylens/controller/UploadController.java#L22) |
| GET | `/upload/blog/delete` | [兼容旧客户端的删除入口，优先使用 DELETE](../src/main/java/com/citylens/controller/UploadController.java#L27) |
| DELETE | `/upload/blog` | [删除本人未引用的图片](../src/main/java/com/citylens/controller/UploadController.java#L32) |
| GET | `/inbox/events` | [订阅实时消息，支持断线补查](../src/main/java/com/citylens/controller/InboxController.java#L29) |
| GET | `/inbox` | [分页获取消息](../src/main/java/com/citylens/controller/InboxController.java#L48) |
| GET | `/inbox/unread` | [未读计数](../src/main/java/com/citylens/controller/InboxController.java#L54) |
| PUT | `/inbox/{id}/read` | [标记已读](../src/main/java/com/citylens/controller/InboxController.java#L59) |

## 优惠券与订单

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/voucher/manage/capabilities` | [查询商品管理权限](../src/main/java/com/citylens/controller/VoucherController.java#L29) |
| POST | `/voucher/seckill` | [创建限时券](../src/main/java/com/citylens/controller/VoucherController.java#L40) |
| POST | `/voucher` | [创建普通券](../src/main/java/com/citylens/controller/VoucherController.java#L51) |
| GET | `/voucher/list/batch` | [一次查询最多 20 家店的在售券](../src/main/java/com/citylens/controller/VoucherController.java#L57) |
| GET | `/voucher/list/{shopId}` | [查店铺的券](../src/main/java/com/citylens/controller/VoucherController.java#L69) |
| GET | `/voucher-order/{id}/history` | [订单状态流水](../src/main/java/com/citylens/controller/VoucherOrderController.java#L46) |
| GET | `/voucher-order/requests/{id}/events` | [订阅抢券进度](../src/main/java/com/citylens/controller/VoucherOrderController.java#L53) |
| GET | `/voucher-order/requests/{id}` | [查询抢券处理结果](../src/main/java/com/citylens/controller/VoucherOrderController.java#L74) |
| GET | `/voucher-order/mine` | [我的订单](../src/main/java/com/citylens/controller/VoucherOrderController.java#L79) |
| GET | `/voucher-order/mine/vouchers` | [我的券](../src/main/java/com/citylens/controller/VoucherOrderController.java#L84) |
| POST | `/voucher-order/seckill/{id}` | [按券 ID 抢券](../src/main/java/com/citylens/controller/VoucherOrderController.java#L89) |
| POST | `/voucher-order/ordinary/{id}` | [按券 ID 领取或下单](../src/main/java/com/citylens/controller/VoucherOrderController.java#L94) |
| POST | `/voucher-order/{id}/pay/mock` | [模拟付款并核对金额](../src/main/java/com/citylens/controller/VoucherOrderController.java#L99) |
| POST | `/voucher-order/{id}/pay/simulate` | [模拟指定支付情形](../src/main/java/com/citylens/controller/VoucherOrderController.java#L109) |
| GET | `/voucher-order/{id}` | [查询本人订单](../src/main/java/com/citylens/controller/VoucherOrderController.java#L115) |
| GET | `/voucher-order/of/voucher/{id}` | [按券 ID 反查本人订单](../src/main/java/com/citylens/controller/VoucherOrderController.java#L120) |
| POST | `/voucher-order/{id}/cancel` | [取消未付款普通订单](../src/main/java/com/citylens/controller/VoucherOrderController.java#L125) |
| POST | `/voucher-order/{id}/refund` | [申请退款](../src/main/java/com/citylens/controller/VoucherUseController.java#L24) |
| POST | `/voucher-order/{id}/credential` | [生成短时核销凭证](../src/main/java/com/citylens/controller/VoucherUseController.java#L30) |
| POST | `/voucher-order/redeem` | [授权店员核销](../src/main/java/com/citylens/controller/VoucherUseController.java#L40) |
| GET | `/voucher-order/pay/sandbox/enabled` | [沙箱开关状态](../src/main/java/com/citylens/controller/SandboxPaymentController.java#L25) |
| POST | `/voucher-order/{id}/pay/sandbox` | [发起沙箱付款](../src/main/java/com/citylens/controller/SandboxPaymentController.java#L30) |
| POST | `/voucher-order/{id}/pay/sandbox/query` | [查询渠道交易](../src/main/java/com/citylens/controller/SandboxPaymentController.java#L35) |
| POST | `/voucher-order/pay/sandbox/notify` | [渠道回调，校验签名](../src/main/java/com/citylens/controller/SandboxPaymentController.java#L41) |

## 商户与观察

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/merchant/shops` | [当前店员获授权的店铺](../src/main/java/com/citylens/controller/MerchantController.java#L21) |
| GET | `/merchant/dashboard` | [查看授权店铺的经营数据](../src/main/java/com/citylens/controller/MerchantController.java#L27) |
| GET | `/experience/capabilities` | [已启用的观察能力](../src/main/java/com/citylens/controller/ExperienceController.java#L21) |
| GET | `/experience/cache` | [同一请求内读取两次店铺](../src/main/java/com/citylens/controller/ExperienceController.java#L26) |
| POST | `/experience/visits` | [产生浏览事件](../src/main/java/com/citylens/controller/ExperienceController.java#L31) |
| GET | `/experience/visits` | [按事件 ID 查询回执](../src/main/java/com/citylens/controller/ExperienceController.java#L36) |
| GET | `/experience/orders/{id}` | [本人的订单任务进度](../src/main/java/com/citylens/controller/ExperienceController.java#L41) |

## 运营与复核

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/ops/activity` | [查询店铺活动统计](../src/main/java/com/citylens/controller/ActivityController.java#L17) |
| GET | `/ops/visitors` | [按店铺汇总访客](../src/main/java/com/citylens/controller/VisitorStatsController.java#L17) |
| GET | `/ops/consistency` | [检查数据一致性](../src/main/java/com/citylens/controller/ConsistencyController.java#L19) |
| POST | `/ops/consistency` | [按类型和批次核对并修复](../src/main/java/com/citylens/controller/ConsistencyController.java#L27) |
| GET | `/ops/seckill/tasks` | [待复核的预约](../src/main/java/com/citylens/reliability/OperationsController.java#L20) |
| GET | `/ops/seckill/dead-letters` | [抢券死信](../src/main/java/com/citylens/reliability/OperationsController.java#L25) |
| GET | `/ops/outbox` | [未完成的业务事件](../src/main/java/com/citylens/reliability/OperationsController.java#L30) |
| POST | `/ops/outbox/{id}/retry` | [重试指定业务事件](../src/main/java/com/citylens/reliability/OperationsController.java#L39) |
| GET | `/ops/messages/failures` | [业务消息消费失败记录](../src/main/java/com/citylens/reliability/OperationsController.java#L44) |
| GET | `/ops/analytics/outbox` | [未投递的分析事件](../src/main/java/com/citylens/reliability/OperationsController.java#L49) |
| GET | `/ops/analytics/failures` | [分析事件失败记录](../src/main/java/com/citylens/reliability/OperationsController.java#L54) |
| POST | `/ops/analytics/outbox/{eventId}/retry` | [重投分析事件](../src/main/java/com/citylens/reliability/OperationsController.java#L59) |
| GET | `/ops/seckill/{id}/reconcile` | [核对券库存](../src/main/java/com/citylens/reliability/OperationsController.java#L64) |
| POST | `/ops/seckill/{id}/publish` | [发布活动](../src/main/java/com/citylens/reliability/OperationsController.java#L69) |
| POST | `/ops/seckill/{id}/recover` | [恢复活动](../src/main/java/com/citylens/reliability/OperationsController.java#L74) |
| POST | `/ops/seckill/requests/{id}/retry` | [重试指定预约](../src/main/java/com/citylens/reliability/OperationsController.java#L79) |
| POST | `/ops/seckill/requests/{id}/fail` | [确认预约失败并补偿](../src/main/java/com/citylens/reliability/OperationsController.java#L84) |

## 运行状态

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/actuator/health` | 基础健康检查，匿名可读 |
| GET | `/actuator/prometheus` | 监控采集，使用独立的 Bearer 凭据或管理员会话 |

## 对话助手

以下 8 个接口均须登录。对话轮次、笔记授权和普通券确认各自校验身份与版本。请勿缓存个人响应、自动重发消息或重复提交确认。详细交互见[助手指南](../agent/README.md#web-api)。

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| POST | `/agent/turns` | [提交一轮消息或页面动作](../src/main/java/com/citylens/controller/AgentTurnController.java) |
| GET | `/agent/turns/{clientTurnId}` | [查询本人轮次进度或最新结果](../src/main/java/com/citylens/controller/AgentTurnController.java) |
| GET | `/agent/turns/{clientTurnId}/events` | [订阅本人正在执行的轮次，仅推送阶段与候选数量](../src/main/java/com/citylens/controller/AgentTurnController.java) |
| GET | `/agent/notes` | [分页读取本人笔记、当前版本及授权状态，可传 before](../src/main/java/com/citylens/controller/AgentNoteController.java) |
| POST | `/agent/notes` | [作者授权当前版本或撤回授权](../src/main/java/com/citylens/controller/AgentNoteController.java) |
| POST | `/agent/checkout/draft` | [核对本人当前名单上的普通券，生成不占库存的草稿](../src/main/java/com/citylens/controller/AgentCheckoutController.java) |
| POST | `/agent/checkout/confirm` | [本人点击确认，免费领取或创建待支付订单，不发起支付](../src/main/java/com/citylens/controller/AgentCheckoutController.java) |
| POST | `/agent/checkout/result` | [按原键查询本人提交结果和当前订单状态](../src/main/java/com/citylens/controller/AgentCheckoutController.java) |
