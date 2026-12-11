#!/usr/bin/env bash
# LinkCast 发版：编译签名 release 包并发布到 GitHub Release。
#
# 前置：
#   1. 在 gradle.properties 里把 versionCode +1、更新 versionName
#   2. 根目录有 keystore.properties（未签名包会被拒绝发布）
#   3. JDK 17（可直接 export JAVA_HOME）
#   4. git 凭据助手里已有 GitHub token（git credential-osxkeychain）
#
# 用法：tools/release.sh
set -euo pipefail
cd "$(dirname "$0")/.."

REPO="Sealandsky/LinkCast"
VERSION=$(sed -n 's/^versionName=//p' gradle.properties)
CODE=$(sed -n 's/^versionCode=//p' gradle.properties)
TAG="v${VERSION}"

TV_APK="app-receiver/build/outputs/apk/release/app-receiver-release.apk"
PHONE_APK="app-sender/build/outputs/apk/release/app-sender-release.apk"
TV_NAME="LinkCast-TV-${TAG}.apk"
PHONE_NAME="LinkCast-Phone-${TAG}.apk"

if [[ ! -f keystore.properties ]]; then
  echo "错误：缺少 keystore.properties，release 包将未签名。请先配置签名凭据。" >&2
  exit 1
fi

# Homebrew 的 openjdk@17 是 keg-only，未软链时 gradlew 找不到 java。
# 注意：macOS 自带 /usr/bin/java 占位程序，command -v java 会成功但运行报
# "Unable to locate a Java Runtime"，所以只认真正可执行的 java。
CANDIDATE=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME:-}/bin/java" ]]; then
  if [[ -x "$CANDIDATE/bin/java" ]]; then
    export JAVA_HOME="$CANDIDATE"
    export PATH="$JAVA_HOME/bin:$PATH"
  fi
fi

echo "=== 版本 ${TAG} (versionCode ${CODE}) ==="
./gradlew :app-receiver:assembleRelease :app-sender:assembleRelease --no-daemon

for f in "$TV_APK" "$PHONE_APK"; do
  [[ -f "$f" ]] || { echo "错误：未找到产物 $f" >&2; exit 1; }
done

# apksigner 才能校验 v2/v3 签名；keytool -printcert -jarfile 只认 v1，会误报
APKSIGNER="$(command -v apksigner || true)"
if [[ -z "$APKSIGNER" ]]; then
  SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}}"
  APKSIGNER=$(find "$SDK_DIR/build-tools" -name apksigner -type f 2>/dev/null | sort | tail -1 || true)
fi
if [[ -n "$APKSIGNER" ]]; then
  for f in "$TV_APK" "$PHONE_APK"; do
    if ! "$APKSIGNER" verify "$f" >/dev/null 2>&1; then
      echo "错误：$f 未签名或签名无效，请检查 keystore.properties。" >&2
      exit 1
    fi
  done
else
  echo "提示：未找到 apksigner，跳过签名校验" >&2
fi

python3 - "$REPO" "$TAG" "$VERSION" "$TV_APK" "$PHONE_APK" "$TV_NAME" "$PHONE_NAME" <<'PY'
import json, subprocess, sys
repo, tag, version, tv_apk, phone_apk, tv_name, phone_name = sys.argv[1:]

token = subprocess.check_output(
    "printf 'protocol=https\\nhost=github.com\\n' | git credential-osxkeychain get 2>/dev/null | grep '^password=' | cut -d= -f2-",
    shell=True, text=True).strip()
if not token:
    sys.exit('错误：无法从 git 凭据助手读取 GitHub token')

H = ['-H', f'Authorization: Bearer {token}', '-H', 'Accept: application/vnd.github+json']
API = f'https://api.github.com/repos/{repo}/releases'

def api(args, label, allow_fail=False):
    p = subprocess.run(['curl', '-fsS'] + args, capture_output=True, text=True)
    if p.returncode != 0:
        if allow_fail:
            return None
        sys.exit(f'{label} 失败: {p.stderr[:400]}')
    return p.stdout

# 复用已有 tag 的 Release，否则新建正式版
raw = api(H + [f'{API}/tags/{tag}'], '查询 Release', allow_fail=True)
if raw:
    rel = json.loads(raw)
    print(f'复用已有 Release: {tag} (id {rel["id"]})')
else:
    body = f'''## LinkCast {tag}

ColorOS 系统设备 → Android 设备的自研投屏方案。**发送端与接收端请同时升级到 {tag}。**

### 下载哪个

| 文件 | 装到 | 说明 |
|---|---|---|
| `{tv_name}` | Android 设备（Android TV / 电视盒子 / 安卓手机） | 接收端，显示本机 IP 与配对码，监听 28900/28901，UDP 发现 28902 |
| `{phone_name}` | ColorOS 系统设备 | 发送端，扫描或填写接收端信息后授权录屏 |

两个 APK 均为正式签名。使用步骤与已知限制见 [README](https://github.com/{repo}#readme)。
'''
    payload = json.dumps({'tag_name': tag, 'name': tag, 'body': body,
                          'draft': False, 'prerelease': False})
    rel = json.loads(api(['-X', 'POST'] + H + ['-H', 'Content-Type: application/json',
                                                '-d', payload, API], '创建 Release'))
    print(f'已创建 Release: {tag} (id {rel["id"]})')

rel_id = rel['id']
existing = {a['name']: a['id'] for a in rel.get('assets', [])}

for path, name in [(tv_apk, tv_name), (phone_apk, phone_name)]:
    if name in existing:
        api(['-X', 'DELETE'] + H +
            [f'https://api.github.com/repos/{repo}/releases/assets/{existing[name]}'],
            f'删除旧 {name}')
    out = api(['-X', 'POST', '-H', f'Authorization: Bearer {token}',
               '-H', 'Content-Type: application/vnd.android.package-archive',
               '--data-binary', '@' + path,
               f'https://uploads.github.com/repos/{repo}/releases/{rel_id}/assets?name={name}&label={name[:-4]}'],
              f'上传 {name}')
    d = json.loads(out)
    print(f'已上传 {d["name"]} ({d["size"]} bytes)')

print(f'发布页: https://github.com/{repo}/releases/tag/{tag}')
PY

echo "完成。记得同步更新 README 的下载文件名与 CHANGELOG（如有）。"
