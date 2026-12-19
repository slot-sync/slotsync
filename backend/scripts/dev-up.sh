#!/usr/bin/env bash
# 使用方法:
#   ./scripts/dev-up.sh           # 启动服务 + 幂等初始化库与账号
#   ./scripts/dev-up.sh --reset   # 先 down -v 删除容器与数据卷，再全新启动
set -e

# GitHub Actions 上直连官方镜像
if [[ -n "${GITHUB_ACTIONS:-}" ]]; then
  export SLOTSYNC_MYSQL_IMAGE="${SLOTSYNC_MYSQL_IMAGE:-mariadb:11}"
  export SLOTSYNC_REDIS_IMAGE="${SLOTSYNC_REDIS_IMAGE:-redis:7-alpine}"
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
COMPOSE=(docker compose -f "$PROJECT_DIR/docs/deployment/docker-compose.dev.yml")

RESET_FLAG=""
if [[ "${1:-}" == "--reset" ]]; then
  RESET_FLAG="1"
fi

if [[ -n "$RESET_FLAG" ]]; then
  echo "♻️  强制重建：删除容器与数据卷..."
  "${COMPOSE[@]}" down -v
fi

echo "🐳 启动 MySQL + Redis..."
"${COMPOSE[@]}" up -d

echo "⏳ 等待就绪..."
# 不用 mariadb-admin ping：它在认证失败时也返回 0（只判服务端存活），首启会假通过。
# 连接必须走 TCP：MariaDB 首次启动会先用 --skip-networking 的临时实例（仅监听 socket）
# 初始化数据目录，然后停掉临时实例、重启正式实例。只连 socket 会在临时实例上假通过，
# 随后的初始化 SQL 正好撞上实例重启，报 ERROR 2002 (HY000) socket '/run/mysqld/mysqld.sock' (2)。
MYSQL_READY=""
for _ in {1..60}; do
  if docker exec slotsync-dev-mysql mariadb --protocol=TCP -h127.0.0.1 -uroot -proot-dev -e "SELECT 1" &>/dev/null; then
    MYSQL_READY="1"
    break
  fi
  sleep 1
done
if [[ -z "$MYSQL_READY" ]]; then
  echo "   ❌ MySQL 60s 内未就绪（root 认证失败或服务未起）"
  exit 1
fi
echo "   ✅ MySQL"
until docker exec slotsync-dev-redis redis-cli ping &>/dev/null; do sleep 1; done
echo "   ✅ Redis"

echo "🌱 初始化库与账号（幂等）..."
docker exec -i slotsync-dev-mysql mariadb --protocol=TCP -h127.0.0.1 -uroot -proot-dev <<'SQL'
CREATE DATABASE IF NOT EXISTS slotsync_dp;
CREATE DATABASE IF NOT EXISTS slotsync_cp;
CREATE USER IF NOT EXISTS 'slotsync'@'%' IDENTIFIED BY 'slotsync-dev';
GRANT ALL PRIVILEGES ON slotsync_dp.* TO 'slotsync'@'%';
GRANT ALL PRIVILEGES ON slotsync_cp.* TO 'slotsync'@'%';
FLUSH PRIVILEGES;
SQL
echo "   ✅ slotsync_dp / slotsync_cp + slotsync 账号"
