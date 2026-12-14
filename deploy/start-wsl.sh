#!/usr/bin/env bash
set -eu
# WSL 冷启动时先等待 Docker 服务就绪。
for attempt in {1..30}; do
    if docker info >/dev/null 2>&1; then
        break
    fi
    sleep 1
done
docker compose up -d --build --wait --wait-timeout 100
docker compose ps
echo "容器已就绪。使用期间请保留窗口，另开终端执行 docker compose down 可停止服务。"
# WSL 可能在没有前台命令时退出，跟随日志让本次会话保持可用。
docker compose logs --tail 3 --follow
