# 参与贡献

感谢你愿意改进 LinkCast。这是一个纯 Java、零第三方依赖的 Android 项目，结构相对简单。

## 开发环境

- JDK 17
- Android SDK（compileSdk 34，通过 `local.properties` 的 `sdk.dir` 或 `ANDROID_HOME` 指定）
- ColorOS 设备（发送端测试）与任意 Android 设备（接收端测试）各一台，同一局域网

## 构建与测试

```bash
./gradlew testDebugUnitTest                                   # 单元测试
./gradlew :app-tv:assembleDebug :app-phone:assembleDebug      # debug 包
./gradlew :app-tv:assembleRelease :app-phone:assembleRelease  # release 包
```

提交前请确保 `./gradlew testDebugUnitTest` 通过。CI 会在每次 push 和 PR 时自动跑测试与 debug 构建。

## 版本号规则

版本集中在 `gradle.properties`：

- `versionCode`：每次发版**必须 +1**（整数），否则用户无法覆盖安装
- `versionName`：面向用户的语义版本（如 `0.2.0`）

两端共用同一版本。协议或鉴权机制变更时，两端必须同步更新，并在 README 里注明升级要求。

## 发布签名

正式发布用的 keystore 与凭据**不得提交到仓库**（`.gitignore` 已排除 `*.jks` 和 `keystore.properties`）。本地签名配置：

在项目根目录创建 `keystore.properties`（勿提交）：

```properties
storeFile=linkcast-release.jks
storePassword=你的store密码
keyAlias=linkcast
keyPassword=你的key密码
```

生成 keystore：

```bash
keytool -genkeypair -v -keystore linkcast-release.jks -alias linkcast \
  -keyalg RSA -keysize 2048 -validity 10000
```

**请妥善保管 keystore 与密码**——丢失后无法为现有用户推送签名一致的更新。未提供该文件时 release 构建仍可完成，但产物未签名。

## 代码约定

- 两端日志 tag 统一为 `LinkCast`（`adb logcat -s LinkCast` 可过滤）
- 新增协议字段需同时更新 README 的协议章节，并兼顾旧版本兼容
- 资源清理路径的 `catch` 若确实可安全忽略，请用 `ignored` 命名并加注释说明原因；不要静默吞掉真实错误

## 提交 PR

1. 说明改动动机与验证方式（哪些设备、什么场景测过）
2. 涉及协议/鉴权的改动请标注破坏性影响
3. 保持 commit 聚焦，一个改动一个提交
