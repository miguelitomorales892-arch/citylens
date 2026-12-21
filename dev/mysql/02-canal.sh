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
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket --user=root <<SQL
CREATE USER 'canal'@'%' IDENTIFIED WITH mysql_native_password BY '$CANAL_PASSWORD';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'canal'@'%';
GRANT SELECT ON \`$MYSQL_DATABASE\`.* TO 'canal'@'%';
SQL
)
