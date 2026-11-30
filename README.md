# 防撤回保活（Anti-Revoke Keep）

> 针对 NT 架构导致防撤回失效而诞生。

一个极小、克制的 Xposed/LSPosed 模块：**只让目标应用的聊天界面在退后台时不进入 stopping，从而不被销毁、不重新查库，让原本已被撤回的消息继续留在屏幕上。**

它不做这些事：

- 不 hook 目标应用进程
- 不碰 native 层、不碰数据库、不碰消息删除链路
- 不修改 oom_adj / 进程优先级
- 不全局拦截所有 Activity（不会造成 Activity 堆积）

它只做一件事：在系统框架（system_server）层，精确拦截目标应用**唯一那个承载聊天界面的 Activity** 的 `addToStopping`。

---

## 原理速览

NT 架构之后，消息撤回的删除动作下沉到了 native 层（`libkernel.so`），Java 层的常规 hook 拦不住物理删除。消息其实**已经被删了**，只是前台聊天界面还拿着内存里的消息列表在显示。

一旦退后台导致界面被销毁，回到前台就得重建界面、重新查库——查不到那条被删的消息，于是显示"没收到"。

所以本模块的思路不是"拦删除"（拦不住），而是**"别让界面重建"**：

```
拦 addToStopping
  → Activity 不进 stopping
  → 聊天界面不销毁
  → 回前台复用内存中的消息列表，不查库
  → 消息仍在屏幕上
```

详细论证见 [`docs/TECHNICAL.md`](docs/TECHNICAL.md)——那份文档完整记录了问题定位过程、走过的死路、以及为什么最终方案是现在这样。

---

## 功能

- 目标应用退后台后，聊天界面保持存活，撤回的消息继续显示
- 精确匹配：只处理目标应用，其他所有应用的 Activity 正常 stopping、正常销毁
- 默认完全静默：不输出任何日志
- 隐藏调试开关：通过系统属性开启日志，仅供排查，普通用户不会接触到

## 兼容性

- Android 8.0+（在 Android 15 上验证通过）
- LSPosed（需要"系统框架"作用域）
- 目标应用：NT 架构版本（在 9.3.90 上验证通过）

> 目标应用必须是单 Activity 架构（聊天界面挂在同一个 Activity 内用 Fragment/View 切换）。这不是所有版本都成立，接入新版本前请先按 `docs/TECHNICAL.md` 里的方法确认 Activity 架构。

---

## 安装

1. 下载 Release 里的 APK 并安装
2. 打开 LSPosed，找到本模块，**只勾选「系统框架」作用域**
3. 启用模块，重启系统
4. 打开目标应用，退到后台测试撤回

**不要勾选目标应用本身**——模块代码只在 system_server 里运行，勾选目标应用没有任何作用。

### 作用域

模块在 `AndroidManifest.xml` 中通过 `xposedscope` 静态声明了作用域为 `android`（系统框架）。LSPosed 会自动 pre-fill；代码中也有硬检查 `if (packageName != "android") return`，双保险。

---

## 调试日志（可选）

默认不输出任何日志。开发者排查时可临时开启：

```bash
adb shell setprop qqaiokeep.log 1
adb logcat -s XposedBridge
```

关闭：

```bash
adb shell setprop qqaiokeep.log 0
```

该属性没有 `persist.` 前缀，**重启后自动失效**，符合"默认静默"。

---

## 构建

```bash
git clone <repo-url>
cd AntiRevokeKeep
JAVA_HOME=<JDK 21 路径> ANDROID_HOME=<Android SDK 路径> ./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

构建配置：AGP 8.6.1 / Kotlin 2.0.21 / Gradle 8.9 / JDK 21 / Xposed API 82 / compileSdk 35。

---

## 已知限制与副作用

- 目标应用会始终保持"有可见 Activity"的状态，可能影响通知推送行为、略微增加内存占用。这是与同类保活方案共享的代价。
- 只能阻止 Activity 进入 stopping；用户主动返回/退出应用走的是 finish 路径，不受影响。
- 跨 Android 大版本时需重新核对 `ActivityRecord.addToStopping` 的签名与字段名。
- 目标应用若改用多 Activity 架构，本方案需要重新设计。

---

## 致谢与许可

方案思路受开源保活模块 **Phoenix**（作者 h3110w0r1d-y）启发——正是通过阅读其源码才定位到 `addToStopping` 这个关键 hook 点。Phoenix 采用 GPL-3.0 协议。

本项目同样采用 [GPL-3.0](LICENSE)。

本项目由开发者独立实现，与目标应用及其厂商无关，仅供个人学习与研究使用。
