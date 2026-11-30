# Minis 1.80（build 111）— 相册加右侧滑块

基线：1.79（052c585, versionCode 110）→ 1.80 / 111。

## 问题
全屏相册 `userScrollEnabled = false`（按下即框选），只能靠"手指贴住上下边缘自动滚"翻页，实际很难发现，用户明确要求"右侧加一个滑块"。

## 做法
- `GalleryPane` 的网格外面包一层 `Box`，右侧叠一个 20dp 宽、满高的 `GridScrollbar`。
- 滑块尺寸/位置全部由 `LazyGridState.layoutInfo` 算：`viewport / (total * rowPitch)` 比例定高度，`firstVisibleItemIndex + firstVisibleItemScrollOffset / rowPitch` 定位置；内容不满一屏时整个不画。
- 拖动走 `detectVerticalDragGestures` → `state.dispatchRawDelta(dragAmount / travel * total * rowPitch)`，绕过 `userScrollEnabled=false`，和边缘自动滚同一条通道。
- 手势在滑块自己的 pointerInput 上，网格的框选手势完全不受影响；滑块只在内容溢出时出现。

## 验证
- 本地无 JDK/Gradle，CI（vd-build）编译；push `feature/minis-1.80` → force-with-lease 覆盖 `origin/feature/media-gallery`。
