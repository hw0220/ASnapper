# ASnapper（贴图截屏 · LSPosed API 102 版）

一款基于 **Modern Xposed API（libxposed API 102）** 的轻量、高效原生 Android（Kotlin）系统级截屏与悬浮贴图工具——把桌面端 **Snipaste / PixPin** 的「秒截 + 常驻贴图 + 标注 + 离线提字」体验带到手机上，已深度适配 **Samsung One UI** 与 **OPPO / 一加 ColorOS**。

> 本版本已完全移除无障碍服务（`AccessibilityService`），改为通过 **LSPosed（libxposed API 102）** 注入 `system`（`system_server`）实现系统级免弹窗截屏、受保护页面（`FLAG_SECURE`）截屏、收起下拉通知栏与 **API 102 热重载**。

---

## 核心功能

### 1. LSPosed API 102 系统级免无障碍截屏
- **现代 libxposed API 102 架构**：
  - 使用 `io.github.libxposed:api:102.0.0` + `io.github.libxposed:service:102.0.0`，遵循 `META-INF/xposed/` 规范（`module.prop`、`java_init.list`、`scope.list`）。
  - 静态作用域仅需 `system`（`system_server`），非目标进程自动调用 `detach()` 零开销退出。
  - 完整实现 **API 102 Hot Reload**（`autoHotReload=true`、`onHotReloading` / `onHotReloaded`、`HookHandle.replaceHook`），首次重启生效后，后续更新模块支持无感热重载无需重启手机。
- **免弹窗 + 绕过 `FLAG_SECURE`**：
  - 通过 `WindowManagerService` UID 鉴权 Binder 桥接直接调用系统级 `ScreenCapture` / `SurfaceControl`（兼容 Android 11–16+），通过 `HardwareBuffer` / `SharedMemory` 零磁盘拷贝回传画面，可自由开关是否允许截取受保护/隐私页面（`FLAG_SECURE`）。
- **系统级底角内滑截屏（重启即生效，零悬浮条）**：
  - 由 `system_server`（`PointerEventDispatcher`）被动监听屏幕 **左下角 / 右下角** 向屏幕内斜向划动，重启手机后无需打开应用即可自动生效；
  - 设置项通过 libxposed `RemotePreferences` 持久化并实时同步：支持一键开关、自由选择 **仅左下角 / 仅右下角 / 左下角和右下角**，以及自定义 **底角触发范围（24–120dp）** 与 **内滑触发距离（32–140dp）**（自动避开边缘返回、底部上滑回桌面与锁屏误触）。
- **快捷磁贴 & 摇一摇 & 延时截屏**：支持下拉快捷开关磁贴（点击自动由 `system_server` 收起通知栏）、摇一摇截屏、即时/3秒/5秒延时截屏、相册选图贴图。

### 2. 区域框选截屏
- 截屏后自由框选局部区域，支持拖动四角/边微调、实时像素尺寸显示，一键「贴图」「编辑」「提字」「分享」或「全屏」。

### 3. 常驻悬浮贴图（支持多图同屏）
- **免进菜单直接缩放**：贴图四角常驻 L 型缩放角标（平时蓝色，双击展开菜单后变红色），单指拖拽任意一角即可按比例缩放，拖动图片中间自由移动。
- **双击展开自适应多行菜单**：随贴图宽度自动折行排成 1 行或工整 2 行，包含：
  - `编辑`：打开标注编辑器（独立任务栈，完成后直接回到原界面并原地更新贴图）
  - `提字`：100% 离线中英文 OCR 提字
  - `历史`：弹出历史截图记录，支持「一起显示」或「替换当前」
  - `分享`：贴图自动贴边并直接唤起系统分享面板，发完轻点边缘标签即可展开原贴图
  - `透明`：0%–80% 实时透明度滑块
  - `贴边`：收起为半透明边缘小标签，随时点开恢复
  - `锁定`：开启点击穿透操作底层应用（下拉通知栏一键解锁）
  - `复制` / `保存` / `关闭`

### 4. 内置标注编辑器 & 离线 OCR
- **标注工具**：画笔、箭头、方框、圆圈、荧光笔、真像素马赛克、高斯模糊、文字批注、7 色盘、粗细调节、撤销/重做。
- **离线 OCR**：内置 Google ML Kit 中文 + 英文识别模型，无需联网，支持合并换行、自由划选、单段点选复制、一键复制全部。

### 5. 临时历史记录 & 开机自启
- 默认不自动写入系统相册（剪贴板优先，不污染相册），保留最近 30 张临时记录。
- 支持开机自启广播监听与电池优化豁免。

---

## 模块使用要求

1. 已安装支持 **libxposed API 102** 的框架（如最新版 LSPosed / Vector 2.2+）。
2. 在框架管理器中启用 **ASnapper**，确认作用域勾选 **系统框架（`system`）**。
3. 首次启用重启一次设备；后续模块升级支持 **API 102 热重载**（也可在首页点击模块状态手动触发）。

---

## 环境与编译

- **当前版本**：见根目录 [`version.properties`](version.properties)（`VERSION_NAME` / `VERSION_CODE` 统一驱动 Gradle、应用界面展示、本地打包脚本与 GitHub Release 标签）
- **最低支持**：Android 11（API 30+）
- **Xposed API**：`io.github.libxposed:api:102.0.0` / `io.github.libxposed:service:102.0.0`
- **编译环境**：JDK 17+ + Android SDK 35 + Gradle 8.9+（Kotlin 2.0.21 + AGP 8.7.3）

```bash
# 编译 Debug APK
gradle assembleDebug
```

Windows 本地配置了 `C:\Android` 工具链时，可直接运行 `build_apk.bat` 一键编译打包。
