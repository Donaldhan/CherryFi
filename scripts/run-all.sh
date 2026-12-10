#!/usr/bin/env bash
# =====================================================================
# 一键验证：启动 MySQL 与应用 -> 核心链路 -> 并发防超扣 -> SQL 不变量
# 依赖：Docker Desktop、Java 17、Maven、curl、python3
# =====================================================================
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
BASE="${BASE:-http://localhost:8080/api/v1}"
MYSQL_URL="${MYSQL_URL:-jdbc:mysql://localhost:3306/cherryfi?useUnicode=true&characterEncoding=utf8&serverTimezone=UTC&allowPublicKeyRetrieval=true&useSSL=false}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-root}"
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

echo "== 1. 检查应用健康状态 =="
if ! curl -sS -m 3 "http://localhost:8080/actuator/health" 2>/dev/null | grep -q '"UP"'; then
  echo "  应用未启动，准备启动 MySQL 与 Spring Boot"
  docker compose up -d
  for i in $(seq 1 60); do
    status="$(docker inspect --format='{{.State.Health.Status}}' cherryfi-mysql 2>/dev/null || true)"
    [ "$status" = "healthy" ] && break
    sleep 3
  done
  [ "$(docker inspect --format='{{.State.Health.Status}}' cherryfi-mysql 2>/dev/null || true)" = "healthy" ] \
    || { echo "MySQL 未就绪"; exit 1; }

  if [ ! -f target/cherry-fi-1.0.0.jar ]; then
    mvn -q -DskipTests package || { echo "构建失败"; exit 1; }
  fi
  MYSQL_URL="$MYSQL_URL" MYSQL_USER="$MYSQL_USER" MYSQL_PASSWORD="$MYSQL_PASSWORD" \
    java -jar target/cherry-fi-1.0.0.jar > /tmp/cherryfi-app.log 2>&1 &
  APP_PID=$!
  echo "  应用启动中 PID=$APP_PID，日志 /tmp/cherryfi-app.log"
  for i in $(seq 1 60); do
    curl -sS -m 2 "http://localhost:8080/actuator/health" 2>/dev/null | grep -q '"UP"' && break
    sleep 2
  done
  curl -sS -m 3 "http://localhost:8080/actuator/health" | grep -q '"UP"' \
    || { echo "应用未就绪"; tail -50 /tmp/cherryfi-app.log; exit 1; }
fi
echo "  应用健康检查通过"

echo "== 2. 核心资金链路验证 =="
bash scripts/verify-core.sh || CORE_FAIL=1

echo "== 3. 并发防超扣验证 =="
bash scripts/verify-concurrency.sh || CONC_FAIL=1

echo "== 4. SQL 不变量校验 =="
docker compose exec -T mysql mysql -u"$MYSQL_USER" -p"$MYSQL_PASSWORD" cherryfi \
  < scripts/sql/verify-invariants.sql | tee /tmp/cherryfi-invariants.log

VIOLATIONS="$(awk -F'\t' '$1 != "check_name" && $2 + 0 > 0 {print}' /tmp/cherryfi-invariants.log)"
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
