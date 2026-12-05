# Minis 1.96 — 附件面板：滚动与多选的手势冲突

## 问题

1.95 的相册网格把 `userScrollEnabled` 设成 `false`，整块网格被 `marqueeGridSelection` 独占：单指一拖就是框选。用户想上滑看下面的照片，结果直接选中了一张。

同时右侧的滚动条实际不可见：视觉宽度 4dp、静止透明度 0.28，在照片墙上等于没有。它存在，但没人找得到。

## 方案

不做"再加一个滑块"，而是把两个手势分开——这也是系统相册、微信的通用心智：

| 手势 | 1.95 | 1.96 |
| --- | --- | --- |
| 单指拖动 | 框选 | **滚动** |
| 长按后拖动 | 无 | **框选**（长按触发一次震动） |
| 单击 | 选中/取消 | 选中/取消（不变） |
| 拖到上下边缘 | 自动滚 + 继续框选 | 不变 |

长按是"进入框选模式"的开关：按下时不抢指针，超过 500ms 才接管，之前的一切交给网格（滚动）或格子（点击）。这解决了争抢，而不是在争抢之上加第三个控件。

滚动条保留，但改成看得见的东西：6dp 宽、静止 45% 不透明、带淡轨道、最小 48dp 高。

## 改动

| 文件 | 改动 |
| --- | --- |
| `ui/chat/AttachSheet.kt` | 网格 `userScrollEnabled = true`；`marqueeGridSelection` 增加 `startOnLongPress` / `onLongPressStart`；长按后改用 Initial pass 消费事件，压住网格滚动；长按瞬间点亮锚点格；`GridScrollbar` 加宽加深加轨道 |
| `res/values/strings.xml` | `media_multi_hint` → "Press and hold, then drag to pick · drag back to undo" |
| `res/values-zh/strings.xml` | `media_multi_hint` → "长按后拖动即多选 · 划回去可取消" |
| `app/build.gradle.kts` | 1.95 (126) → 1.96 (127) |

紧凑条（最近照片，一行高、本就不需要滚动）保持原来的"按下即框选"，用 `startOnLongPress = false` 区分。

## 验证

- `:app:compileGithubDebugKotlin` ✅
- `:app:assembleGithubDebug` ✅
- 手测点：上滑能翻页；长按震动后拖动可连选；长按不动松手只选一张；框选拖回可取消；拖到边缘继续滚；滚动条可见可拖。

## 风险

- 网格恢复原生滚动后，滚到顶继续下拉会走 `ModalBottomSheet` 的下拉关闭，属系统标准行为。
- 长按 500ms 内开始移动即判定为滚动，不会误选；长按后才接管，不再有中途抢手势。
