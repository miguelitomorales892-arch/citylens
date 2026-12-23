import { randomBytes } from "node:crypto";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";

const root = new URL("../", import.meta.url);
// Restrict the host directory. Compose mounts only the individual files into
// the unprivileged Python container, whose UID may differ from the host UID.
mkdirSync(new URL("secrets/", root), { recursive: true, mode: 0o700 });
for (const name of ["deepseek", "bailian"]) {
  try {
    writeFileSync(new URL("secrets/" + name + ".key", root), "", { mode: 0o644, flag: "wx" });
  } catch (error) {
    if (error.code !== "EEXIST") throw error;
  }
}
const template = readFileSync(new URL(".env.example", root), "utf8");
const env = template.replace(
  /^(MYSQL_ROOT_PASSWORD|MYSQL_PASSWORD|CANAL_PASSWORD|CITYLENS_MONITOR_TOKEN|CITYLENS_AGENT_TOKEN)=$/gm,
  // Canal 用同一口令登录并向 MySQL 注册副本。24 个随机字节用 base64url 编码后为 32 个 ASCII 字符。
  (_, key) => key + "=" + randomBytes(24).toString(key === "CANAL_PASSWORD" ? "base64url" : "hex"),
);
try {
  writeFileSync(new URL(".env", root), env, { mode: 0o600, flag: "wx" });
  console.log("已为本地 Compose 环境生成 .env。");
} catch (error) {
  if (error.code !== "EEXIST") throw error;
  const existing = readFileSync(new URL(".env", root), "utf8");
  const password = existing.match(/^CANAL_PASSWORD=([A-Za-z0-9_.-]+)$/m)?.[1];
  if (password && password.length > 32) {
    console.error("已保留现有 .env。CANAL_PASSWORD 超过 32 个字符，请按 README 的 Canal 升级步骤更新。");
    process.exitCode = 1;
  } else {
    console.log("已保留现有 .env。请确认五个必填项均已设置，包括独立的 CITYLENS_AGENT_TOKEN。");
  }
}
