# QQ 防撤回保活（QQ Anti-Revoke KeepAlive）

> [!NOTE]
> **AI 辅助声明｜AI-Assisted Project**
> 本项目由开发者借助人工智能工具完成研究与实现。人工智能参与了代码编写、逆向分析与文档整理；所有技术结论均经开发者独立审阅、复核与实机验证。项目按 GPL-3.0 协议开源，欢迎审查与指正。

**仓库地址**：https://github.com/XuanhezZ/QQ-AntiRevoke-KeepAlive

> 针对 QQ NT 架构导致防撤回失效而诞生。Xposed / LSPosed 模块，精准 Activity 保活，解决 QQ 后台防撤回失效问题。

关键词：QQ 防撤回、QQ 保活、NT 架构防撤回失效、Xposed 防撤回、LSPosed 模块、Activity 保活、后台消息撤回拦截。

一个极小的 Xposed/LSPosed 模块：**只让目标应用唯一那个承载聊天界面的 Activity 不进 stopping，界面不重建、不查库，被撤回的消息就继续留在屏幕上。**

不做的事：不 hook 目标应用进程、不碰 native/数据库/删除链、不改 oom_adj、不全局拦截 Activity。

## 原理

NT 架构后删除下沉 native（`libkernel.so`），Java hook 拦不住物理删除。**在后台**，撤回会把本地库里的消息物理删除；只是前台界面还持有内存消息列表，所以前台看不出来。退后台若界面被销毁，回前台重建查库 → 查不到 → 显示"没收到"。

注意区分两种"看不见消息"：上面这种是**消息真的被删了**（后台失效，本模块要解决的）；另一种是错误 hook 导致的**UI 刷新滞后**——MSF 收包推送正常、消息在库里也在，只是红点和列表不刷新，进会话才看到（详见技术档案 6.4/6.9）。两者机制完全不同。

本模块不拦删除（拦不住），改为**别让界面重建**：

```
拦 addToStopping → Activity 不进 stopping → 界面不销毁
  → 回前台复用内存 MsgList，不查库 → 消息仍在
```

完整论证见 [`docs/TECHNICAL.md`](docs/TECHNICAL.md)。

## 安装

1. 安装 APK
2. LSPosed 中**只勾选「系统框架」**作用域
3. 启用模块，重启系统

不要勾选目标应用——代码只在 system_server 运行，勾了没用。Manifest 已静态声明 `xposedscope = ["android"]`，代码里也有 `if (packageName != "android") return` 硬检查。

## 兼容

Android 8+（在 15 上验证），LSPosed，目标应用 NT 架构版本（在 9.3.90 上验证）。要求目标为单 Activity 架构；接入新版本前请先确认。

## 调试日志（默认关闭）

```bash
adb shell setprop qqaiokeep.log 1      # 开
adb logcat -s XposedBridge
adb shell setprop qqaiokeep.log 0      # 关
```

属性无 `persist.` 前缀，重启自动失效。

## 构建

```bash
JAVA_HOME=<JDK21> ANDROID_HOME=<SDK> ./gradlew assembleRelease
```

AGP 8.6.1 / Kotlin 2.0.21 / Gradle 8.9 / Xposed API 82 / compileSdk 35。

## 限制

- 应用保持前台态，可能影响通知推送、略增内存（与同类方案共有）
- 只拦 stopping，拦不了用户主动退出
- 跨 Android 大版本需重核 `ActivityRecord` 签名与字段

## 作者

**XuanhezZ** — https://github.com/XuanhezZ

## 许可与致谢

GPL-3.0 © 2026 XuanhezZ，详见 [LICENSE](LICENSE)。

方案受不死鸟（Phoenix，h3110w0r1d-y，GPL-3.0）启发——正是读其源码才定位到 `addToStopping` 这个关键 hook 点：https://github.com/Xposed-Modules-Repo/com.h3110w0r1d.phoenix

本项目由 XuanhezZ 独立实现，与目标应用及其厂商无关，仅供个人学习研究。

**项目主页**：https://github.com/XuanhezZ/QQ-AntiRevoke-KeepAlive
