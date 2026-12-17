#!/usr/bin/env bash
# =====================================================================
# 一键验证：启动 MySQL 与应用 -> 核心链路 -> 并发防超扣 -> SQL 不变量
# 依赖：Java 17、Maven、curl、python3；数据库支持 docker compose 或本机 MySQL
#   DB_MODE=auto|docker|local（默认 auto：mysql 容器在跑用 docker，否则用本机）
#   MYSQL_BIN 可指定本机 mysql 客户端路径（默认 PATH 中的 mysql）
# =====================================================================
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
DB_MODE="${DB_MODE:-auto}"                # auto | docker | local
APP_PORT="${APP_PORT:-8080}"
HEALTH_URL="${HEALTH_URL:-http://localhost:${APP_PORT}/actuator/health}"
BASE="${BASE:-http://localhost:${APP_PORT}/api/v1}"
MYSQL_URL="${MYSQL_URL:-jdbc:mysql://localhost:3306/cherryfi?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-123456}"
MYSQL_BIN="${MYSQL_BIN:-mysql}"           # 本机客户端，可指向 homebrew mysql@5.7
# 本机 MySQL 场景从 MYSQL_URL 解析 host/port（无端口时回落 3306）
MYSQL_HOST="${MYSQL_HOST:-$(printf '%s' "$MYSQL_URL" | sed -E 's#^jdbc:mysql://([^:/?]+).*#\1#')}"
MYSQL_PORT="${MYSQL_PORT:-$(printf '%s' "$MYSQL_URL" | sed -E 's#^jdbc:mysql://[^:/?]+:([0-9]+).*#\1#')}"
case "$MYSQL_PORT" in ''|*[!0-9]*) MYSQL_PORT=3306 ;; esac
APP_PID=""

cleanup() {
  if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
    echo "停止应用 PID=$APP_PID"
    kill "$APP_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

if ! java -version 2>&1 | grep -qE '"(17|2[0-9])'; then
  for candidate in /Library/Java/JavaVirtualMachines/jdk-17.jdk/Contents/Home "$HOME/.sdkman/candidates/java/17"*; do
    if [ -x "$candidate/bin/java" ]; then
      export JAVA_HOME="$candidate"
      export PATH="$candidate/bin:$PATH"
      break
    fi
  done
fi

if [ "$DB_MODE" = "auto" ]; then
  if docker compose ps --status running --services 2>/dev/null | grep -qx mysql; then
    DB_MODE=docker
  else
    DB_MODE=local
  fi
fi

echo "== 1. 检查应用健康状态 (DB_MODE=$DB_MODE) =="
if ! curl -sS -m 3 "$HEALTH_URL" 2>/dev/null | grep -q '"UP"'; then
  echo "  应用未启动，准备启动 Spring Boot"
  if [ "$DB_MODE" = "docker" ]; then
    docker compose up -d
    for i in $(seq 1 60); do
      status="$(docker inspect --format='{{.State.Health.Status}}' cherryfi-mysql 2>/dev/null || true)"
      [ "$status" = "healthy" ] && break
      sleep 3
    done
    [ "$(docker inspect --format='{{.State.Health.Status}}' cherryfi-mysql 2>/dev/null || true)" = "healthy" ] \
      || { echo "MySQL 未就绪"; exit 1; }
  else
    echo "  使用本机 MySQL ${MYSQL_HOST}:${MYSQL_PORT}（客户端 ${MYSQL_BIN}）"
    if ! MYSQL_PWD="$MYSQL_PASSWORD" "$MYSQL_BIN" -h"$MYSQL_HOST" -P"$MYSQL_PORT" -u"$MYSQL_USER" \
         -e "SELECT VERSION();" 2>/dev/null; then
      echo "  本机 MySQL 不可连接，请检查 MYSQL_URL 与客户端路径"; exit 1
    fi
    if ! MYSQL_PWD="$MYSQL_PASSWORD" "$MYSQL_BIN" -h"$MYSQL_HOST" -P"$MYSQL_PORT" -u"$MYSQL_USER" \
         -e "CREATE DATABASE IF NOT EXISTS cherryfi DEFAULT CHARACTER SET utf8mb4;" 2>/dev/null; then
      echo "  创建数据库 cherryfi 失败，请检查账号权限"; exit 1
    fi
    if lsof -iTCP:"$APP_PORT" -sTCP:LISTEN >/dev/null 2>&1; then
      echo "  端口 $APP_PORT 已被占用，请停止占用进程或设置 APP_PORT"; exit 1
    fi
  fi

  if [ ! -f target/cherry-fi-1.0.0.jar ]; then
    mvn -q -DskipTests package || { echo "构建失败"; exit 1; }
  fi
  MYSQL_URL="$MYSQL_URL" MYSQL_USER="$MYSQL_USER" MYSQL_PASSWORD="$MYSQL_PASSWORD" \
    java -jar target/cherry-fi-1.0.0.jar > /tmp/cherryfi-app.log 2>&1 &
  APP_PID=$!
  echo "  应用启动中 PID=${APP_PID}，日志 /tmp/cherryfi-app.log"
  for i in $(seq 1 60); do
    curl -sS -m 2 "$HEALTH_URL" 2>/dev/null | grep -q '"UP"' && break
    sleep 2
  done
  curl -sS -m 3 "$HEALTH_URL" | grep -q '"UP"' \
    || { echo "应用未就绪"; tail -50 /tmp/cherryfi-app.log; exit 1; }
fi
echo "  应用健康检查通过 ($HEALTH_URL)"

echo "== 2. 核心资金链路验证 =="
bash scripts/verify-core.sh || CORE_FAIL=1

echo "== 3. 并发防超扣验证 =="
bash scripts/verify-concurrency.sh || CONC_FAIL=1

echo "== 4. SQL 不变量校验 =="
SQL_LOG=/tmp/cherryfi-invariants.log
SQL_EXPECTED_CHECKS=48
if [ "$DB_MODE" = "docker" ]; then
  echo "  执行器: docker compose (mysql 容器)"
  docker compose exec -T -e MYSQL_PWD="$MYSQL_PASSWORD" mysql mysql -u"$MYSQL_USER" --force cherryfi \
    < scripts/sql/verify-invariants.sql > "$SQL_LOG" 2>&1 || SQL_FAIL=1
else
  echo "  执行器: 本机 mysql -h$MYSQL_HOST -P$MYSQL_PORT"
  MYSQL_PWD="$MYSQL_PASSWORD" "$MYSQL_BIN" -h"$MYSQL_HOST" -P"$MYSQL_PORT" -u"$MYSQL_USER" --force cherryfi \
    < scripts/sql/verify-invariants.sql > "$SQL_LOG" 2>&1 || SQL_FAIL=1
fi
cat "$SQL_LOG"

CHECKS="$(grep -c '^check_name' "$SQL_LOG" || true)"
if [ "$CHECKS" -ne "$SQL_EXPECTED_CHECKS" ]; then
  echo "不变量检查项不完整: 期望 $SQL_EXPECTED_CHECKS 项, 实际 $CHECKS 项"
  SQL_FAIL=1
fi

VIOLATIONS="$(awk -F'\t' '$1 != "check_name" && $2 + 0 > 0 {print}' "$SQL_LOG")"
if [ -n "$VIOLATIONS" ]; then
  echo "存在不变量违规:"
  echo "$VIOLATIONS"
  SQL_FAIL=1
fi

echo
if [ -n "${CORE_FAIL:-}${CONC_FAIL:-}${SQL_FAIL:-}" ]; then
  echo "验证失败，请检查上方输出"
  exit 1
fi
echo "全部验证通过"
