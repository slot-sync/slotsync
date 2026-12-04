#!/usr/bin/env bash
set -e
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"

echo "🐳 启动 MySQL + Redis..."
docker compose -f "$PROJECT_DIR/docs/deployment/docker-compose.dev.yml" up -d

echo "⏳ 等待就绪..."
until docker exec slotsync-dev-mysql mariadb-admin ping -h localhost -uroot -proot-dev --silent &>/dev/null; do sleep 1; done
echo "   ✅ MySQL"
until docker exec slotsync-dev-redis redis-cli ping &>/dev/null; do sleep 1; done
echo "   ✅ Redis"

echo "🌱 初始化库与账号（幂等）..."
docker exec -i slotsync-dev-mysql mariadb -uroot -proot-dev <<'SQL'
CREATE DATABASE IF NOT EXISTS slotsync_dp;
CREATE DATABASE IF NOT EXISTS slotsync_cp;
CREATE USER IF NOT EXISTS 'slotsync'@'%' IDENTIFIED BY 'slotsync-dev';
GRANT ALL PRIVILEGES ON slotsync_dp.* TO 'slotsync'@'%';
GRANT ALL PRIVILEGES ON slotsync_cp.* TO 'slotsync'@'%';
FLUSH PRIVILEGES;
SQL
echo "   ✅ slotsync_dp / slotsync_cp + slotsync 账号"