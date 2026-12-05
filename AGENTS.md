# OpenMinis（Android fork）项目规则

## 构建与发版：不在本地编译，走 GitHub Actions

本机只用来改代码和推提交。不要再为这个仓库搭本地 Android 工具链（JDK / SDK / NDK / Gradle），也不要本地出包给测试。

1. 改代码；需要发新版本时 bump `src/android/app/build.gradle.kts`：
   - `versionCode` 单调 +1（App 靠它判断有没有新版）
   - `versionName` 同步，Release 名就是它
2. `git commit`，`git push origin feature/doubao-asr`。
3. push 触发 `.github/workflows/doubao-asr-build.yml`：runner 现场编 `rclone.aar`、`proot`、装 SDK，跑 `assemblePerf`，并把 APK 发成以 `versionName` 命名的 GitHub Release。
4. 手机端打开 App →「检查更新」→ 下载安装，即为最新包。CI 包统一用仓库内 `ci-keys/vd-test.keystore` 签名，可以原地覆盖上一版 CI 包。

注意：

- 本地 `assembleGithubDebug` 用的是机器级 debug key，和 CI 包签名不同，二者互相 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能覆盖同源包。
- 不要提交 `src/android/local.properties`、`src/android/app/libs/rclone.aar`、`**/build/`。
- 一次 push 约 7–8 分钟出包；改了代码就看 CI 结果，红了改完再推。
