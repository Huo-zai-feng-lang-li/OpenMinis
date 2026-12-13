# `/usr/local/bin` 里的 `android-*` 为什么是 146–151B 的 stub

## 现象

沙箱内执行 `ls -l /usr/local/bin/android-*`，每个文件只有 146–151 字节，内容大致是：

```sh
#!/bin/sh
# minis-offload-handler: android-shizuku-cli
exit 69
```

`/usr/local/bin` 本身是一个 overlay/bind 挂载点，磁盘上的这份 stub 永远不会被改写成真正的实现。直接编辑它没有意义：下一次 rootfs 启动会被 `PRootKernel.installHandlerStubs()` 重写回去。

## 真正发生了什么

1. 沙箱里的 shell 执行 `android-shizuku-cli …`。
2. PRoot 在 `execve` 处拦截这个路径（stub 只是为了让 `PATH` 查找和 `ls` 有一个实体）。
3. 拦截器把 argv、cwd、环境变量和调用方 session id 通过抽象 socket 发给 App 进程的 `NativeOffloadServer`。
4. App 内注册的同名 handler（`MinisApp` 中 `NativeOffloadServer.register("android-shizuku-cli", …)` 等）执行真正的工作，返回 `(exitCode, output)`。
5. PRoot 把 output 放进 guest 的临时文件，并把这次 `execve` 改写成 `/bin/cat <tmpfile>`。于是 shell 看到的是 stdout，退出码是 handler 返回的码。

因此：

- **排查实现**：改 `src/android/app/src/main/java/com/openminis/app/sandbox/offload/` 下的 handler；不要改 stub。
- **排查“命令不存在”**：检查 App 是否注册了该名字，以及 `PRootKernel.installHandlerStubs()` 是否在本次 rootfs 启动时写过 stub。
- **排查“exit 69”**：说明这次 `execve` **没有被拦截**（stub 自己执行了）。常见原因：App 进程未运行、抽象 socket 不可达、路径不在拦截表内。
- **排查输出被截断/为空**：handler 已经返回，问题在 guest 侧读临时文件或 `-q` 格式化。

## 本次修复涉及的文件

| 层 | 位置 |
|---|---|
| stub 安装 | `PRootKernel.installHandlerStubs()`（未改） |
| 注册 | `MinisApp.kt`（M4 增加 `EnvelopeAdapter` 包装） |
| 实现 | `sandbox/offload/*OffloadHandler.kt` |
| 跨进程辅助 | `shizuku/IMinisShell.aidl`、`MinisShellHostService.kt`、`MinisShellClient.kt` |

结论：`ls` 看到的字节数不代表实现大小；判断一个 CLI 是否真的工作，要看它的 `--version` / `--help` 输出和退出码，而不是文件大小。
