# CityLens Agent 1.0 · 问问觅城

「问问觅城」是首页的对话助手。可以从一句预算要求开始，逐步缩小找店范围，再核对笔记依据、优惠券或本人订单进度。领券、下单和付款仍需本人在相应页面操作。

## 体验一轮对话

1. 在仓库根目录按[快速开始](../README.md#快速开始)启动整站。用[测试号码和本地验证码](../README.md#试一次从探店到领券)登录。
2. 回到首页，打开「问问觅城」。先问「看看有哪些店铺分类」，再问「找美食，评分至少4.5，人均100以内」。这两个问题都无需定位。
3. 当列表中至少有两家店时，追问「第二家在哪里」。也可以重新找店，试试「美食，必须有包厢」，查看门店旁的笔记依据。示例笔记只覆盖部分店铺，缺少证据时无法确定店内设施。

## 请求如何处理

| 组件 | 职责 |
| --- | --- |
| [网页](../frontend/scripts/agent/guide.js) | 发送消息、显示可追问的门店卡片，管理定位和偏好授权 |
| [Java 对话入口](../src/main/java/com/citylens/controller/AgentTurnController.java) | 校验登录用户、处理轮次和重试，调用[业务查询工具](../src/main/java/com/citylens/agent/tools) |
| [Python 规划器](app/services/planner.py) | 用 LangGraph 解析受支持的意图与条件，返回结构化结果 |
| [笔记检索](app/rag/service.py) | 按候选店铺检索[合成笔记快照](../src/main/resources/agent/notes.json)，返回可以复核的片段标识 |

1.0 是整套应用的发布版本。Python 工程版本和 [v2 接口协议](app/api/v2/openapi.json)独立编号。网页只访问 Java 的[对话接口](../docs/api.md#对话助手)，不需要 Python 服务令牌。

网页、Java 和 Python 随整套应用一起启动。只有需要解析或检索的对话请求才调用 Python。用户可以全程使用店铺、领券和订单页面，无需先打开助手。若 Python 暂时离线，这些页面仍由 Java 直接提供服务。

## 默认配置与范围

[开发环境](../dev/docker-compose.yml)使用 `fixed` 本地规则和 `keyword` 关键词检索。镜像构建完成后，解析和检索均无需云模型、向量数据库或付费 API。示例笔记快照日期为 2026-12-22，不随用户发帖自动更新。默认模式支持预设任务，复杂或含糊的问题可能需要补充条件。持续高负载容量仍待验证。

Java 和 Python 共用本机生成的独立随机令牌 `CITYLENS_AGENT_TOKEN`。请将它保存在本地 `.env` 文件中。Python 只加入内部网络，不映射宿主机端口。建议从全新的目录运行[初始化脚本](../dev/init-env.mjs)。若沿用已有的环境文件，请补齐独立随机令牌，避免复用数据库口令。

若助手暂时不可用，在仓库根目录执行 `docker compose --env-file .env -f dev/docker-compose.yml ps -a`。检查 `agent` 是否健康、`java` 是否启动完成。若能查分类但无法核对笔记，再检查快照挂载和版本。服务健康检查不覆盖笔记内容。

## 离线测试

准备 Python 3.12 和 uv。在仓库根目录执行以下命令。首次同步依赖可能需要联网，测试本身使用本地样例与模拟服务。

```bash
cd agent
uv sync --locked --python 3.12 --no-default-groups --group test
uv run --no-sync python -B -m pytest -q -p no:cacheprovider tests/contract tests/model tests/cases/test_samples.py legacy/test_stub.py
```

这组测试覆盖接口契约、规划、检索、样例和兼容性。HTTP 回放需要单独的模拟服务，未纳入上述命令。[Java 与前端测试](../README.md#构建与测试)从仓库根目录运行。
