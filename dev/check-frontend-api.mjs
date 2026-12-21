// 在仓库内只读核对路由。只解析本项目使用的 Spring 注解和 api(...) 表达式，不执行页面源码。
import { readFileSync, readdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const read = (name) => readFileSync(join(root, name), "utf8");
const issues = [];
const key = (route) => route.replace(/\{[^/}]+\}/g, "{}");
const server = new Set();
const frontend = new Map();

function add(collection, route, origin) {
  if (collection.has(route)) issues.push(origin + " 重复路由 " + route);
  collection.add(route);
}

function compare(expected, actual, source) {
  for (const route of expected) if (!actual.has(route)) issues.push(source + " 缺少 " + route);
  for (const route of actual) if (!expected.has(route)) issues.push(source + " 多出 " + route);
}

// 包括类级别前缀为空、无参数注解和多行 value 映射。
const java = "src/main/java";
for (const file of readdirSync(join(root, java), { recursive: true })) {
  if (!file.endsWith(".java")) continue;
  const text = read(join(java, file));
  if (!/@RestController\b/.test(text)) continue;
  const prefix = text.match(/@RequestMapping\(\s*"([^"]*)"/)?.[1] || "";
  for (const [, verb, args] of text.matchAll(/@(Get|Put|Post|Patch|Delete)Mapping\b(?:\(([^)]*)\))?/g)) {
    const suffix = args?.match(/"([^"]*)"/)?.[1] || "";
    const path = "/" + (prefix + "/" + suffix).split("/").filter(Boolean).join("/");
    add(server, verb.toUpperCase() + " " + path, file);
  }
}
const endpoints = read("src/main/resources/application.yaml").match(/exposure:\s+include:\s*([^\r\n]+)/);
if (!endpoints) throw Error("未找到 Actuator 暴露配置");
for (const name of endpoints[1].split(",")) add(server, "GET /actuator/" + name.trim(), "Actuator");

// 支持当前用到的字符串拼接、简单三元表达式和局部路径变量。未知写法需人工核查。
function paths(input, aliases) {
  const expr = input.trim();
  const nested = expr.match(/\(([^()]*\?[^()]*:[^()]*)\)/);
  if (nested) return paths(nested[1], aliases).flatMap((value) =>
    paths(expr.replace(nested[0], JSON.stringify(value)), aliases));
  const choice = expr.match(/^[^?]+\?\s*([^:]+):(.+)$/s);
  if (choice) return [...paths(choice[1], aliases), ...paths(choice[2], aliases)];
  let all = [""];
  for (const part of expr.split(/\s*\+\s*/)) {
    let values = aliases.get(part);
    if (/^"[^"]*"$/.test(part)) values = [JSON.parse(part)];
    if (!values && /^!?[\w.]+(?:\.get\("id"\))?$/.test(part)) values = ["{}"];
    if (!values) throw Error("未识别的路径片段 " + part);
    all = all.flatMap((prefix) => values.map((value) => prefix + value));
  }
  return all;
}

const seen = new Set();
function scan(file) {
  if (seen.has(file)) return;
  seen.add(file);
  const text = read(file);
  for (const [, local] of text.matchAll(/(?:import\s*\(\s*|(?:import|from)\s+)["'](\.\/[^"']+\.js)["']/g)) {
    scan(join(dirname(file), local));
  }
  for (const call of text.matchAll(/\bapi\(\s*/g)) {
    const tail = text.slice(call.index + call[0].length);
    // app.js 的透传函数将同一个调用传给组件，由组件中的调用点决定路由。
    if (tail.startsWith("path, options)") && text.slice(0, call.index).endsWith("return ")) continue;
    const match = tail.match(/^((?:[^,()]|\([^()]*\))+)([,)])/);
    if (!match) throw Error("无法识别 " + file + " 中的请求 " + tail.slice(0, 60));
    const options = match[2] === "," ? tail.slice(match[0].length) : "";
    const verb = options.match(/^\s*\{[^{};]*?\bmethod:\s*"(\w+)"/)?.[1] || "GET";
    const aliases = new Map();
    // 只考虑调用之前的赋值，重新声明同名局部变量时清除旧路径。
    const assignments = /^\s*(?:(const|let) )?(\w+)\s*=\s*([^;]+);/gm;
    for (const [, declaration, name, expr] of text.slice(0, call.index).matchAll(assignments)) {
      if (!/^(path|endpoint)$/.test(name) || !expr.includes('"/')) continue;
      const prior = declaration ? [] : aliases.get(name) || [];
      aliases.set(name, [...prior, ...paths(expr, aliases)]);
    }
    for (const path of paths(match[1], aliases)) {
      const route = verb + " " + path;
      if (!frontend.has(route)) frontend.set(route, new Set());
      frontend.get(route).add(file.replaceAll("\\", "/"));
    }
  }
}
for (const entry of ["frontend/index.html", "frontend/admin.html"]) {
  for (const [, source] of read(entry).matchAll(/<script[^>]+src="\/(scripts\/[^"]+)"/g)) {
    scan(join("frontend", source));
  }
  if (entry === "frontend/index.html") {
    for (const route of frontend.keys()) {
      if (/^\w+ \/ops\//.test(route) || /^(POST|PUT|DELETE|PATCH) \/(shop|voucher)(\/|$)/.test(route)) {
        issues.push("用户前台引入了后台操作 " + route);
      }
    }
  }
}

const direct = new Set();
for (const file of ["docs/api.md", "docs/frontend-coverage.md"]) {
  const listed = new Set();
  for (const row of read(file).split(/\r?\n/)) {
    const match = row.match(/^\| (GET|POST|PUT|DELETE|PATCH) \| `(\/[^` ]+)` \|/);
    if (!match) continue;
    const route = match[1] + " " + match[2];
    add(listed, route, file);
    const link = row.match(/\[页面直连\]\(\.\.\/([^)]+)\)/);
    if (link) {
      add(direct, key(route), file);
      if (!frontend.get(key(route))?.has(link[1])) issues.push(route + " 对应脚本需复核 " + link[1]);
    }
  }
  compare(server, listed, file);
}
compare(direct, new Set(frontend.keys()), "网页请求");
if (issues.length) {
  console.error(issues.join("\n"));
  process.exitCode = 1;
} else {
  console.log("已核对 " + server.size + " 个服务入口，其中网页直连 " + direct.size + " 个。");
}
