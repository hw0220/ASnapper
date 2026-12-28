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
- **系统级双指下滑截屏（重启即生效，零悬浮条）**：
  - 由 `system_server`（`PointerEventDispatcher`）被动监听屏幕**任意位置双指同时下滑**，重启手机后无需打开应用即可自动生效；
  - 设置项通过 libxposed `RemotePreferences` + `RemoteFile` 持久化并实时同步：支持一键开关与自定义 **下滑触发距离（40–200dp，默认 90dp）**（自动避开三指截屏、双指缩放与锁屏误触，触发时自动截断底层触摸流）。
- **快捷磁贴 & 摇一摇 & 延时截屏**：支持下拉快捷开关磁贴（点击自动由 `system_server` 收起通知栏）、摇一摇截屏、即时/3秒/5秒延时截屏、相册选图贴图。

### 2. 区域框选截屏
- 截屏后自由框选局部区域，支持拖动四角/边微调（精致 1/2 尺寸细 L 角标）、实时像素尺寸显示，**在截图选区内双击即可快速取消截屏**，纯图标浮窗菜单一键「全屏 / 返回」、「分享」、「提字」、「编辑」、「历史」或「贴图」。

### 3. 常驻悬浮贴图（支持多图同屏）
- **免进菜单直接缩放**：贴图采用纯白外框线，四角常驻精致 1/2 细 L 型缩放角标（平时蓝色，双击展开菜单后变红色），单指拖拽任意一角即可按比例缩放，拖动图片中间自由移动。
- **双击展开固定 2 排 × 5 列居中纯图标菜单**（横竖屏均固定在悬浮窗下方居中显示，不受贴图尺寸影响）：
  - 第一排：`编辑` / `提字` / `历史` / `分享` / `透明`
  - 第二排：`贴边` / `锁定` / `复制` / `保存` / `关闭`

### 4. 极简聚合标注编辑器 & 离线 OCR
- **标注工具**：纯黑双排聚合纯图标交互（带横向拉伸展开动效）——上排统一共用**颜色（5 色展开）**与**笔触（5 档渐大白点展开）**；下排 6 个圆形工具支持原地纯图标横向展开：
  - `箭头`（实心 / 空心）、`方框`（方框 / 圆形 + 共同实心填充）、`画笔`（画笔 / 荧光笔 + 3 档透明度）、`文字`（白色字形外描边 + 右下角拖动缩放）、`马赛克`（1–5 级强度 + 透明灰框选打码）、`序号`（①②③ 自动递增 + 重计数从 1 开始）；
  - **2 次编辑状态**：点击已绘制标识（除荧光笔/马赛克外）显示居中浅蓝色线条，支持拖动移动、实时换色/换笔触/改扩展样式，并在下方菜单正中心显示垃圾桶删除按钮；点击空白/非编辑区或切换其他工具退出。支持双指缩放/平移与编辑区外双击撤销。
- **离线 OCR**：内置 Google ML Kit 中文 + 英文识别模型，无需联网，支持合并换行、自由划选、单段点选复制、一键图标化分享/复制全部。

### 5. 分享水印、临时历史记录 & 开机自启
- **分享图片水印**：可在「概览」页一键开关并自定义水印文本，支持 **单水印（正中）/ 斜行水印（右上至左下对角连线）/ 密集水印（满屏舒朗斜行平铺）** 3 个等级，仅在分享时生效，不修改原图与历史记录。
- 默认不自动写入系统相册（剪贴板优先，不污染相册）；临时记录上限支持在 **10–200 张**间自由设置（默认 30 张），支持**多选批量分享（单张/多图）**、**批量删除**与**一键清空**。
- 支持系统级双指下滑开机自生效（含 ColorOS 17 冷启动穿透与触摸截断）与电池优化豁免。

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
