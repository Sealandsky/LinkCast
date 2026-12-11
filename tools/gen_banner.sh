#!/usr/bin/env bash
# 同步生成两份 banner：docs 页头高清图 与 Android TV 入口横幅。
# 需要 macOS（swift + sips）。改设计请编辑 tools/gen_banner.swift。
set -euo pipefail
cd "$(dirname "$0")/.."

RAW=/tmp/linkcast_banner_raw.png
TV=/tmp/linkcast_banner_tv.png
DOCS_OUT=docs/banner.png
APP_OUT=app-receiver/src/main/res/drawable-xhdpi/app_banner.png

swift tools/gen_banner.swift

# 1) README 页头：1280x720 高清版（Retina 2x 原始输出，重写为标准 PNG）
sips -s format png "$RAW" --out "$DOCS_OUT" >/dev/null

# 2) Android TV banner：320x180dp @xhdpi = 640x360
sips -z 360 640 "$RAW" --out "$TV" >/dev/null
sips -s format png "$TV" --out "$APP_OUT" >/dev/null

echo "已生成:"
echo "  $DOCS_OUT  (1280x720, README 页头)"
echo "  $APP_OUT   (640x360, Android TV 入口)"
echo "改完 banner 需重新编译 release APK 并更新 GitHub Release 附件。"
