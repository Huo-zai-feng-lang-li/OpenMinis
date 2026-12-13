# `minis-config` / `android-*` 的 JSON 契约（M4）

适用范围：所有通过 Minis offload 暴露给沙箱 shell 的 CLI。三类 CLI（shizuku / a11y / vd）在 handler 内直接产出本契约；其余九个旧 CLI 由 `sandbox/offload/OffloadEnvelope.kt` 的 `EnvelopeAdapter` 在注册点统一包装。

## 成功

```json
{"ok": true, "data": <object | array | null>}
```

退出码 `0`。个别 CLI 会在 `data` 之外额外带 `tool` / `action` / `timestamp`（sessions、scheduled），这些是稳定字段，不属于 envelope 本身。

## 失败

```json
{"ok": false, "error": {"code": "INVALID_ARGS", "message": "..."}}
```

- `error.code` 是稳定标识（`INVALID_ARGS`、`DISPLAY_NOT_FOUND`、`USER_NOT_FOUND`、`PACKAGE_NOT_FOUND`、`VD_NOT_FOUND`、`NODE_NOT_FOUND`、`TEXT_NOT_FOUND`、`CONFIRMATION_REQUIRED`、`NOT_SUPPORTED`、`OPERATION_FAILED`、`INTERNAL` 等）。
- `error.message` 是人类可读原因，**不含** Java 堆栈帧（`\tat …`）。
- 允许在 `error` 内附加字段（如 `session_id`）。

## 退出码

| 码 | 含义 |
|---|---|
| 0 | 成功（含 `--help`、`--version`） |
| 2 | 参数错：未知 flag、缺必填参数、目标 display/user/package 不存在、需要 `--force` 的确认缺失 |
| 1 | 运行错：命令执行失败、超时、内部异常、未找到（`VD_NOT_FOUND`/`NODE_NOT_FOUND`/`TEXT_NOT_FOUND`/`NOT_SUPPORTED`） |
| 77 | a11y 专用：服务未开启 / 权限被 Restricted Setting 挡住（不属于 0/1/2 契约） |

`EnvelopeAdapter` 把其它非 0/2 的退出码折算为 1，并保留 77 原样透传。

## `--help` 与纯文本输出

- `--help` / `-h` / `help` 在任意位置都是纯帮助：exit 0、无副作用、不包 envelope。
- 成功但 handler 仍返回散文的（例：`android-weather` 旧式 `lat lon` 位置参数），适配器输出 `{"ok":true,"data":{"text":"…"}}`；推荐调用方使用带子命令的 JSON 形式。
- `-q/--quiet/--compact` 在包装之后仍作用于最终 envelope。

## R2 补充（2026-12-13 回归）

- `display set --display <vd>` 先执行 `wm size/density -d`，再用进程内 `DisplayManager.getRealMetrics` 复核。若 ROM 返回 0 但显示尺寸/密度没变，返回 `NOT_SUPPORTED`（exit 1），不再把请求值写进 `after` 假报成功。主屏 `--force` 路径同样复核，主屏零写入保护不变。
- `input tap/swipe/key/text --display N` 先校验 display 存在；未知 id 返回 `DISPLAY_NOT_FOUND`（exit 2），合法 VD 继续走 `input -d N`。
- `minis-config` 旧式 `{ok:false,error:"unknown_path",reason:"…"}` 在适配器边界归一为 `{ok:false,error:{code:"UNKNOWN_PATH",message:"…"}}`；直接由 handler 产生的参数错也已改为嵌套 `error`。

## 破坏性变更

以下输出形态发生变化，依赖旧格式的脚本需要按上表调整：

1. `android-device`：顶层由裸对象变为 `{ok,data}`；内存字段改为设备口径（`total_memory_mb`/`available_memory_mb`，来自 `/proc/meminfo`），JVM 堆改为 `process_heap_*_mb`；storage 的 GB/MB 字段由字符串改为数字。
2. `android-photos` / `android-contacts` / `android-calendar` / `android-weather` / `minis-model-use` / `minis-config` / `minis-scheduled`：成功体统一包一层 `data`；错误统一为 `error.code`。
3. `minis-sessions-cli`：错误由 `data.error` 移到顶层 `error`；未知子命令/参数错不再把帮助文本拼在 JSON 之后。
4. 未知子命令：纯文本 + exit 2 变为 JSON 错误 + exit 2（`INVALID_ARGS`）。
