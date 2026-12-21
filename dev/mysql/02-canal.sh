#!/bin/sh
# The official MySQL entrypoint executes or sources this file on first initialization.
(
  set -eu
  case "$CANAL_PASSWORD" in
    ''|*[!a-zA-Z0-9_.-]*)
      echo 'Use letters, digits, underscores, dots or hyphens in CANAL_PASSWORD.' >&2
      exit 1
      ;;
  esac
  if [ "${#CANAL_PASSWORD}" -gt 32 ]; then
    echo 'CANAL_PASSWORD must be at most 32 ASCII characters for replica registration.' >&2
    exit 1
  fi
  # 已有数据卷只在部署者显式指定时更新 Canal 账号，其他数据库账户保持不变。
  action=CREATE
  if [ "${1:-}" = "--update-existing" ]; then
    action=ALTER
  fi
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket --user=root <<SQL
$action USER 'canal'@'%' IDENTIFIED WITH mysql_native_password BY '$CANAL_PASSWORD';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'canal'@'%';
GRANT SELECT ON \`$MYSQL_DATABASE\`.* TO 'canal'@'%';
-- Canal 的表结构快照会枚举 performance_schema。只开放配置表的名称列以便 SHOW FULL TABLES。
GRANT SELECT (NAME) ON performance_schema.setup_consumers TO 'canal'@'%';
SQL
)
