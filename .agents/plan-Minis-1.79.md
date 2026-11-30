# Minis 1.79（build 110）— 1.78 真机两条回归

基线：1.78（b8710df, versionCode 109）→ 1.79 / 110。

## A. 相册里最后一张选不中/取消不掉
- 真因：`marqueeGridSelection` 用 `pointerInput(Unit)` 只装一次，`onTap` 捕获的是**面板首次组合时**的 `toggle`，而它闭包里的 `preselected` 永远是空 map。
  于是每次点选都走 `onSelect`，永远走不到 `onDeselect` —— 选中后再点取消无效，看起来就是"最后一张取消不掉"。
- 修法：`GalleryPane` 用 `rememberUpdatedState(onToggle)`、`CollapsedPane` 用 `rememberUpdatedState(onTapEntry)`，手势里只调用 holder 的当前值。
  拖选路径本来就用 `pickedOf()`/`onCommit` holder，所以一直是好的 —— 与用户"能拖不能点取消"的描述一致。

## B. 加号面板上滑不能进全屏
- 真因：1.78 让照片条接管手势后，`stripDrag` 直接把父级的"上滑展开"挡掉；照片条占了 0.52 面板的大半，于是上滑彻底没反应。
- 修法：在 marquee 里自己判"上滑"：
  1) 抬手速度 `vy < -900px/s` 且纵向占优（1.4 倍）→ 展开；
  2) 手指拖出照片条**上边缘 24dp** → 展开（慢速上滑兜底）。
  命中任一条都清掉乐观态、不提交选择。父级仍由 `stripDrag` 拦，避免双重触发。

## 顺带
- 按下不再立刻画格：位移过 touchSlop 才开画，点击不闪徽标、上滑不闪一列。
- 父级"上滑展开"逻辑（-48dp 阈值）保持不变，只在照片条以外的区域生效。

## 验证
- 本地无 JDK/Gradle，以 CI（vd-build）为编译门；push `feature/minis-1.79` → force-with-lease 覆盖 `origin/feature/media-gallery`。
