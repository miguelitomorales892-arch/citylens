import { spawnSync } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import "./init-env.mjs";

if (process.exitCode) process.exit(process.exitCode);
const cwd = fileURLToPath(new URL("../", import.meta.url));
const options = ["compose", "--env-file", ".env", "-f", "dev/docker-compose.yml"];

function compose(args, { capture = false, probe = false } = {}) {
  const result = spawnSync("docker", [...options, ...args], {
    cwd, encoding: "utf8", windowsHide: true,
    stdio: capture || probe ? ["ignore", "pipe", "pipe"] : "inherit",
    timeout: probe ? 8000 : undefined,
  });
  if (result.status !== 0) {
    if (probe) return "";
    if (result.stderr) console.error(result.stderr.trim());
    console.error("启动失败，请检查 Docker、Compose 和上面的错误信息。");
    process.exit(1);
  }
  return (result.stdout || "").trim();
}

compose(["config", "--quiet"]);
const id = () => compose(["ps", "-q", "agent"], { capture: true });
const previous = id();
compose(["up", "-d", "--build"]);
// A changed secret file need not change the Compose service hash. Re-read the
// keys and recheck the index on repeat starts without restarting the database.
if (previous && id() === previous) {
  compose(["up", "-d", "--no-deps", "--force-recreate", "agent"]);
}

const origin = "http://" + compose(["port", "web", "80"], { capture: true });
const probe = `import http.client, json
c = http.client.HTTPConnection("127.0.0.1", 8000, timeout=3)
c.request("GET", "/health")
r = c.getresponse()
assert r.status == 200
print(json.dumps(dict(mode=json.load(r)["mode"], provider=r.getheader("X-CityLens-Provider"),
                      index=r.getheader("X-CityLens-Index"))))`;
const end = Date.now() + 15 * 60_000;
let last = "";
while (Date.now() < end) {
  const raw = compose(["exec", "-T", "agent", "python", "-c", probe], { probe: true });
  const agent = raw && JSON.parse(raw);
  let java = false;
  try {
    const response = await fetch(origin + "/api/actuator/health", {
      signal: AbortSignal.timeout(4000), redirect: "error",
    });
    java = response.ok && (await response.json()).status === "UP";
  } catch {
    // The gateway can start before Maven finishes downloading dependencies.
  }
  const status = [
    java ? "Java 已就绪" : "等待 Java，首次启动需下载 Maven 依赖",
    agent ? `助手 ${agent.mode}，示例快照向量来源 ${agent.provider ?? "未配置"}，示例索引 ${agent.index ?? "未配置"}` : "等待助手",
  ].join(" · ");
  if (status !== last) console.log(status);
  last = status;
  if (java && agent && agent.index !== "pending") {
    console.log("找店只引用作者逐篇授权的笔记，授权前没有可引用的正文。");
    console.log("打开 " + origin + "/ ，登录后使用「问问觅城」。");
    if (agent.index === "ready") process.exit(0);
    console.error("主站已就绪，向量索引未就绪。请检查 Milvus、笔记快照和百炼配置。");
    break;
  }
  await sleep(5000);
}
console.error("未能确认整套服务就绪。容器已保留，可执行以下命令检查启动日志。");
console.error("docker compose --env-file .env -f dev/docker-compose.yml logs --tail=60 java agent milvus");
process.exitCode = 1;
