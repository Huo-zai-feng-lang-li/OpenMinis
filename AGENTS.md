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
- 纯文档 / 计划 / 脚本提交不会触发构建（workflow 已 `paths-ignore`：`**.md`、`.agents/**`、`docs/**`、`scripts/**`）。

## 多 Agent 并行：一个 worktree 一条分支

两个 Agent 同时改 Android 代码时，用 `git worktree` 隔离，不要共用同一个工作区。共用的后果是未提交改动混在一起、`app/build/` 互相覆盖、提交时误带上对方的半成品。

1. 每个 worktree 独占一条分支，分支名带功能域：`fix/virtual-display-lockdown`、`feat/session-fork` 之类。同一条分支不能在两个 worktree 同时 checkout，这是 git 的硬约束，正好当隔离线。
2. `versionCode` / `versionName` 只由**一个人**在合并收尾时改。两边各改各的必然撞号；版本号落后的包装到手机上会被系统拒绝（Android 不许降级），表现为「安装失败但看不出原因」。
3. 合并前先 `git rebase feature/doubao-asr`，再 push 触发 CI。**不要在各自的 worktree 里打 tag 或发 Release**：tag 名和 Release 名都按 `versionName` 走，会互相覆盖。
4. 已知的高冲突文件，合并时优先看：`src/android/app/build.gradle.kts`（版本号）、`src/android/app/src/main/res/values*/strings.xml`。

当前分工（2026-12-05）：主 worktree `feature/doubao-asr` 负责会话分叉与附件面板手势；`.work/vd-1.98` 上的 `fix/virtual-display-lockdown` 负责虚拟屏改造。

