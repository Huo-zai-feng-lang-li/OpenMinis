# CLI 封装层缺陷修复（FIXLIST 2026-12-13）

## 范围

只动 FIXLIST：4 BLOCKER / 12 MAJOR / 14 MINOR。ROM 限制、预期错误、"非 bug · 勿修"清单零改动。
涉及文件集中在 `src/android/app/src/main/java/com/openminis/app/{sandbox/offload,display,shizuku,accessibility}`。

## 基线

- 分支 `feature/doubao-asr`，工作树干净（2.04 / versionCode 1333）。
- 本机无 adb、无设备；JDK/SDK 在 `C:\dev`，但项目规则禁止本地出包。验收以"设备侧脚本 + 代码证据"交付，真实设备跑数标明未执行。
- 证据包：`minis-cli-bugfix-kit-2026-12-13.zip`（FIXLIST / REPORT / evidence）。

## 关键裁决

### B3：不是"ROM 不给私有组"，是 App 侧读不到组

证据链：

1. `MinisShellHostService.createVirtualDisplay` 在返回 displayId 前校验 `displayGroup(id)`，`null || <= 0` 直接抛错（`MinisShellHostService.kt` 私有组守卫）。
2. 报告里 `create` 返回 `trusted:true, displayGroupId:-1`。若宿主校验通过，说明宿主读到的组 **> 0**；`-1` 只可能来自 App 侧反射失败。
3. `VdDisplayInfo.groupOf()` 的注释自己写着 "-1 when unreadable"，而 AOSP `Display.DEFAULT_DISPLAY_GROUP` 恰好也是 `-1`；同一常量承担"读不到"和"主屏组"两种语义。
4. 因此 `backgroundSafe:false`、`selfcheck` 的 `DISPLAY_GROUP_UNSHARED` 都是**读数假象**；报告里"屏继承锁屏/电源态"没有实测证据（未做锁屏对照）。

结论：按 A 方案执行"组非 >0 一律 SHELL_CREATION_FAILED"，但判据取**宿主权威值**（AIDL 新增 `displayGroupId`），不取 App 反射值。宿主明确报 <=0 时才失败并释放；宿主读不到时同样失败，message 指明 ROM 限制。这样既满足决议，又不会误杀真实私有屏。

B4 联动：复用判据 `displayGroupId > 0` 保持不变，但值改为宿主权威值；因此复用从"永不命中"变为可达。

### M1：容量

`IdleOnly` 回收 + 2 块硬上限。达到上限且无 idle 屏时返回 `CAPACITY`（不静默杀活跃屏），并在帮助里写明。

## 实施顺序

1. 参数层：`OffloadArgs` 支持负数取值 + 短选项取值。
2. B1 / M6 / M11：`activity start` 专用解析、`activity top` 正则、`--help` 全局拦截、栈帧清洗。
3. B2：a11y `find` 位置参数 + 显示域 + 空根重试；`tap text` 走 `rootsForDisplay`。
4. B3 / B4：AIDL `displayGroupId`、宿主权威组、`DEFAULT_DISPLAY_GROUP=-1`、selfcheck 口径。
5. MAJOR：M1 sweep、M2 display set 作用域、M5 uid、M7/M8/M9/M10/M12、M3 校验、M4 信封适配器。
6. MINOR + 文档 + 验收脚本。

## 状态

2026-12-13：代码改动完成（B1–B4 / M1–M12 / MINOR ①–⑯），文档与验收脚本已写；本机无 adb，设备验收命令未执行，报告见 `docs/cli-fix-2026-12-13.md`。
