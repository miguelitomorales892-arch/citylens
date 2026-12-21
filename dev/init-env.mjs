import { randomBytes } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";

const root = new URL("../", import.meta.url);
const template = readFileSync(new URL(".env.example", root), "utf8");
const env = template.replace(
  /^(MYSQL_ROOT_PASSWORD|MYSQL_PASSWORD|CANAL_PASSWORD|CITYLENS_MONITOR_TOKEN)=$/gm,
  (_, key) => key + "=" + randomBytes(24).toString("hex"),
);
try {
  writeFileSync(new URL(".env", root), env, { mode: 0o600, flag: "wx" });
  console.log("已为本地 Compose 环境生成 .env。");
} catch (error) {
  if (error.code !== "EEXIST") throw error;
  console.log("已保留现有 .env。请确认四个必填项均已设置。");
}
