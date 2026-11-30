# 技术档案：为什么防撤在后台失效，以及最终如何解决

> 本文记录一次完整的逆向排障过程：从现象出发，逐一证伪错误假设，最终定位根因并给出最小干预方案。
> 全文不依赖任何未公开的内部资料，所有结论均可由公开源码、反编译结果和运行时日志复核。
> 文中以"开发者"指代实际研究者，隐去一切个人与设备信息。

---

## 目录

1. [现象与判据](#1-现象与判据)
2. [背景：两条架构分水岭](#2-背景两条架构分水岭)
3. [关键谜题：为什么开保活就不失效](#3-关键谜题为什么开保活就不失效)
4. [被逐一证伪的假设](#4-被逐一证伪的假设)
5. [决定性发现：单 Activity 架构](#5-决定性发现单-activity-架构)
6. [根因链条（完整版）](#6-根因链条完整版)
7. [方案选型：为什么是 addToStopping](#7-方案选型为什么是-addtostopping)
8. [最终实现](#8-最终实现)
9. [验证与数据](#9-验证与数据)
10. [方法论教训](#10-方法论教训)
11. [附录：可复核的证据清单](#11-附录可复核的证据清单)

---

## 1. 现象与判据

### 1.1 唯一判据

整个研究过程中，判据始终只有一个：

> **界面上那条消息还在不在。**

其他一切信号都不是判据：

- 灰条（"有人撤回了一条消息" / "没收到"）——只是提示与定位信息，不代表拦截成功或失败
- 数据库里删没删——不是判据，因为用户看不到数据库
- native hook 挂没挂上——"挂上了"不等于"拦到了"
- `getSingleMsg` 查没查到——是中间环节，不是最终现象

这个判据的确立非常重要，它挡住了后续无数次"日志显示 hook 成功了所以成功了"的误判。

### 1.2 现象描述

- 目标应用在前台时，防撤回正常——撤回后消息留在界面上
- 目标应用退到后台一段时间后，防撤回失效——回到前台时消息消失，只留灰条
- 开启某开源保活模块的「Activity 保活」开关后，即使退到后台，防撤回依然有效
- 仅把进程 adj 调整为 -900 而不开该开关，无效

最后一条是整件事的引子：**adj 调高没用，保活 Activity 才有用，为什么？**

---

## 2. 背景：两条架构分水岭

要理解失效，先要理解目标应用历史上经历过的架构变迁。

### 2.1 老架构（NT 之前）

以 8.9.58 为代表。特征：

- **没有** `libkernel.so` / `libMSFKernel.so`（NT 架构的标志库）
- 消息撤回的删除动作**全部在 Java 层**完成，调用链大致为：

```
MessageFacadeImpl.handleRevokedNotifyAndNotify
  → QQMessageFacade.A2
  → BaseMessageManager.l → m → b.A
  → IMessageFacade.removeMsgByUniseq()
```

- 存在"先落库后处理撤回"的缓冲机制，处理撤回时消息已经在库里

**为什么老架构防撤回有效**：常见模块在 Java 门面入口用 `setResult(null) + list.clear()` 一口吞掉撤回包，删除链路根本不执行，消息留住。这一层被本项目称为 **Legacy Java hook**。

### 2.2 NT 架构

以 9.3.90 为代表。特征：

- 引入 `libkernel.so` / `libMSFKernel.so`
- 消息撤回的删除**下沉到 native 层**：

```
native_onMsfPush
  → dispatcher → HandleRecallMsgNotify / RecallGroupSysMsg
  → msg_recall_mgr 的 task worker
  → DoDeleteMsgs → MsgDbMgr 物理 DELETE
```

- 原有三层 hook 在 NT 上全部失效：
  - **V1 native hook**：callback 为空，挂上了也不拦删；AOB 特征码随版本失配，经常根本挂不上
  - **V2 Java hook（onMsfPush）**：只负责出灰条，不拦删
  - **Legacy Java hook**：在 NT 上是死代码（真实设备上 `handleRevokedNotifyAndNotify` 零命中，NT 的 C2C/群撤回走的是另一条路径）

**这就是"NT 之后才失效"的根因**：删除动作跑到了 Java hook 够不着的地方。

### 2.3 但前台为什么没事

既然消息已被物理删除，为什么前台测试防撤回是正常的？

因为**前台聊天界面还持有内存中的消息列表**。删除发生在数据库，界面显示的是内存副本。只要界面不重建，用户就看不到删除的结果。

失效发生在界面重建的那一刻——这才是问题的真正落点。

---

## 3. 关键谜题：为什么开保活就不失效

这是整个研究中最烧脑、也最绕的一段。最初的问题是：

> "为什么开启 Activity 保活后防撤回不失效；只把 adj 设为 -900 不开保活，挂后台一段时间就失效？"

为了回答它，走过一系列弯路（详见第 4 节）。但后来意识到——**这个问法本身是错的**。

### 3.1 问题里藏着的错误前提

问法隐含一个假设：**保活做了某个主动的保护动作**，比如提高了进程优先级、阻止了某个清理、冻结了某个状态。

于是研究方向一直是"保活到底做了什么好事"。

### 3.2 真相：问"它阻止了什么"，而不是"它做了什么"

防撤回本来就该生效。是"不开保活"这个状态让失效条件成立了。开保活没做任何好事，它只是**没让那个破坏发生**。

开保活时：
```
拦 addToStopping
  → Activity 不进 stopping
  → 聊天界面不销毁
  → 回前台复用内存中的 MsgList
  → 不查库
  → 被删的消息仍在屏幕上
```

不开保活时：
```
Activity 正常进 stopping
  → 聊天界面销毁
  → 回前台重建 → loadFirstPage → 从库重读
  → 原消息已被 native 物理删除
  → 查不到 → "没收到"
```

所以"为什么开保活不失效"的答案是：**它压根没让失效的条件成立。**

### 3.3 一个讽刺的副产物

正因为追着这个问题去读那个保活模块的源码，才意外拿到 `addToStopping` 这把钥匙。最终做成的方案，正是直接复刻这个"什么都不做、只是别让它停"的动作。

绕了一大圈，答案一直是最简单的那句：**别让 Activity 停，界面就不重建，消息就不丢。**

---

## 4. 被逐一证伪的假设

以下假设全部经过验证并被推翻。记录在此，避免重复踩坑。

### 4.1 MaxAdj / oom_adj 假设

- **假设**：保活模块通过改进程 oom_adj 让系统认为应用在前台，从而不删消息
- **证伪**：研究者实测把 adj 设为 -900 无效；且该保活模块的 MaxAdj 配置默认是关闭的
- **补充认知**：手动设 adj 是直接写数字，OomAdjuster 会周期性重算并覆盖；而"有可见 Activity"是 OomAdjuster 计算 adj 的**输入**，从源头生效。两者不是一回事。

### 4.2 进程冻结 / freezer 假设

- **假设**：后台进程被系统 freezer 冻结（SIGSTOP），导致 Java 层回调不执行
- **证伪**：抓 logcat，后台窗口内目标进程持续有网络活动，`freezing` 列表中没有它；且实测后台 36 分钟仍在收包

### 4.3 应用自身后台自杀机制

- **假设**：应用有 `ProcessExitManager` 之类的定时 idle 检查，到点 `killProcess(myPid())`，杀进程导致失效
- **代码事实**：确实存在这套机制——`onTrimMemory` / 定时检查 → `checkProcessIdleIndeed`（反射读 `ActivityThread.mActivities.isEmpty()`）→ 延时执行 killProcess
- **证伪**：
  - `AppRuntime.isProcessIdle()` 基类直接 `return false`，主进程走不到自杀路径
  - 配置开关构造函数未赋值（默认 false）
  - 设备实测日志中该机制零命中

### 4.4 onTrimMemory 清缓存假设

- **假设**：`onTrimMemory` 触发清消息缓存，导致 `getSingleMsg` 查不到
- **证伪**：栈显示清的是 `SkinEngine.releasePreloadDrawableCache`——皮肤预加载 drawable 的 UI 缓存（反射 `mNinePatch` 字段在新 Android 上不存在而抛异常），与消息缓存、数据库无关

### 4.5 前后台标志假设（在应用进程内 hook）

- **假设**：native 层通过读取 Java 层的 `isBackgroundStop` / `GuardManager` / `isApplicationForeground()` 判断前后台，hook 这些查询方法返回 true 即可
- **证伪**：
  - hook 查询方法返回值 → 完全空转，因为内核根本没调用这些方法
  - hook `Foreground.onStop` 让计数不归零 → 引起"消息收到但 UI 不刷新"的副作用，因为 `isCurrentProcessForeground()` 也由同一计数驱动，被一起改坏了
  - 强制 `isBackgroundStop=false` → 同样破坏正常调度

### 4.6 native 删除链 hook 假设

- **假设**：在 native 层找到"撤回专属 + 能阻止物理删除 + 不误伤 + 跨版本"的 hook 点
- **证伪**：用设备真 so 静态反汇编，从 dispatcher 到 `DoDeleteMsgs` 的 BL 图上**零条可达路径**——物理删除由 task worker 间接调用，静态追不到
- **补充**：直接 hook `DoDeleteMsgs` 虽有效但会误伤发送方自己的本地删除，且特征码在该应用安装包中零命中，跨版本不可用

### 4.7 Java 层吞包假设

- **假设**：在 V2 `onMsfPush` 的 hookBefore 里识别撤回包并 `setResult(null)`，让 PB 不进 kernel
- **实测**：编译成功、装机成功，但撤回照样发生
- **结论**：V2 时机可能晚于 kernel 删除，或识别逻辑未覆盖实际路径。此路放弃。

---

## 5. 决定性发现：单 Activity 架构

### 5.1 如何发现的

研究者打开聊天界面后，用 `dumpsys activity activities` 与 `dumpsys window` 交叉验证，同时截图确认界面内容。

结果：系统层面整个应用**只有一个 Activity**：

```
com.tencent.mobileqq/.activity.SplashActivity
```

没有 `AIOActivity`、没有 `ChatActivity` 实例。

### 5.2 含义

NT 架构把聊天界面做成了 `SplashActivity` 这个壳内部的 Fragment / View 切换。所谓"AIO 销毁"，实质是**壳内部视图被替换**，不是 Activity 被销毁。

这对方案设计是决定性的好消息：

- 只需要保住这一个 Activity
- 它是单实例，天然不会堆积——正好满足"不能造成 Activity 堆积"的要求
- 不需要关心聊天界面的内部结构，保住壳就等于保住内容

### 5.3 与旧认知的关系

早期文档里说"AIO 不销毁 → 消息留住"，当时以为是 Activity 级别的销毁。现在精确化为：**Activity 进 stopping 导致其内部视图状态被换掉，回前台重建时查库**。机理一致，落点更准。

---

## 6. 根因链条（完整版）

把所有证据串起来：

```
用户撤回消息
    ↓
PB 包下发（后台照常收包，无前后台门控）
    ↓
V2 onMsfPush 收到，出灰条（这是灰条的唯一来源）
    ↓
native 层 msg_recall_mgr task worker
    ↓
DoDeleteMsgs → MsgDbMgr 物理 DELETE（Java hook 够不着）
    ↓
数据库里那条消息已不存在
    ↓
【分叉点】
    ├─ 界面未销毁（开保活 / 前台）
    │    → 内存 MsgList 仍在 → 消息照常显示 → "防撤回成功"
    │
    └─ 界面被销毁（不开保活 + 退后台）
         → 回前台重建 → loadFirstPage 从库重读
         → getSingleMsg 查空 → 写"没收到"灰条
         → 消息消失 → "防撤回失效"
```

**核心结论**：失效发生在"界面重建那一刻的查库"，不在撤回包到达那一刻。撤回包始终照常到达、照常删除，只是有没有被界面"看见"的区别。

---

## 7. 方案选型：为什么是 addToStopping

### 7.1 候选切入点对比

| 切入点 | 位置 | 问题 |
|---|---|---|
| native `DoDeleteMsgs` | libkernel.so | 误伤发送方、特征码零命中、跨版本不可用 |
| native dispatcher / hub | libkernel.so | 不在删除链上，拦了也删 |
| Java `onMsfPush` 吞包 | 应用进程 | 实测无效 |
| `isBackgroundStop` / GuardManager | 应用进程 | 空转或破坏 UI 调度 |
| oom_adj | system_server | 手动设值被重算覆盖 |
| **`ActivityRecord.addToStopping`** | **system_server** | **源头拦截，精确可控** |

### 7.2 addToStopping 的优势

`ActivityRecord.addToStopping` 是 Activity 进入 stopping 状态的**总闸门**（Android framework 标准方法）：

```java
void addToStopping(boolean scheduleIdle, boolean deferred, String reason)
```

在它的 before hook 里 `param.result = null` 即可让这次 stopping 不发生。这比在应用进程里拦下游事件早一层——等事件传到 `Foreground.onStop` 时，WM 层早已标记 stopping，界面销毁链已经启动。

### 7.3 进程边界是硬约束

`ActivityRecord` 是 system_server 私有的类。**模块必须注入 system_server（LSPosed 勾选"系统框架"）才碰得到它。** 只勾目标应用等于白装——代码根本不会被加载到有 `ActivityRecord` 的进程里。

这不是代码技巧能绕过的，是 Android 的进程隔离。

### 7.4 精确匹配，避免堆积

参考方案（Phoenix）用调用栈白名单判断（`makeInvisible` / `completePause`），会**全局拦截所有应用**的 stopping，导致 Activity 堆积。

本模块改为两个字段精确匹配（Android 15 AOSP 的 `ActivityRecord` 字段）：

- `packageName`：等于目标包名才处理
- `shortComponentName`：等于目标 Activity 才拦截

其余一切 Activity 全部放行，正常 stopping、正常销毁。这是本模块与参考方案的本质区别，也是"不堆积"的保证。

---

## 8. 最终实现

整个模块只有一个类、约 40 行有效代码：

```kotlin
class AIOKeepHook : IXposedHookLoadPackage {
    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        if (lp.packageName != "android") return   // 只在 system_server 生效
        runCatching {
            val ar = XposedHelpers.findClass("com.android.server.wm.ActivityRecord", lp.classLoader)
            XposedBridge.hookAllMethods(ar, "addToStopping", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val r = p.thisObject ?: return
                    if (XposedHelpers.getObjectField(r, "packageName") != QQ) return
                    val n = XposedHelpers.getObjectField(r, "shortComponentName") as? String ?: return
                    if (n.replace("/.", ".") == KEEP) {
                        p.result = null
                        log("skip stopping: $n")
                    }
                }
            })
        }.onFailure { log("fail: ${it.message}") }
    }
}
```

设计要点：

- **只在 system_server 运行**：进程边界决定
- **全程 try-catch + runCatching**：system_server 里抛异常可能导致软重启，读字段失败就放行，宁可不生效也不拖垮系统
- **字符串形式兼容**：`shortComponentName` 可能是 `pkg/.activity.X` 或全类名，统一 `replace("/.", ".")` 后比较
- **日志默认关闭**：通过反射读 `android.os.SystemProperties`，只有 `qqaiokeep.log == "1"` 才输出，避免日常使用产生噪音
- **静态作用域声明**：Manifest 里 `xposedscope` 指向 `["android"]`

---

## 9. 验证与数据

### 9.1 hook 生效验证

开启隐藏日志后，logcat 中出现：

```
(system)[com.ModQQ.Keep,XposedBridge,...] QQAIOKeep: skip stopping: com.tencent.mobileqq/.activity.SplashActivity
```

关键点：

- 进程是 `system` 而非应用进程，证明 hook 挂在 system_server
- 目标是 SplashActivity，与单 Activity 架构的发现一致
- 多次触发，说明退后台流程确实走到了这个 hook

### 9.2 功能验证

判据（界面上消息在不在）：**通过**。退后台后撤回，回前台消息仍显示。

### 9.3 防堆积验证

30 秒间隔两次采样：

| 指标 | 第一次 | 30 秒后 |
|---|---|---|
| 系统层 ActivityRecord（去重） | 1 | 1 |
| 进程内 Activities 计数 | 5 | 5 |
| TOTAL PSS | ~608 MB | ~608 MB |

系统层始终只有 1 个 Activity 实例，无堆积、内存稳定。

### 9.4 结论

- hook 确实在 system_server 生效
- 功能判据达成
- 不堆积得到数据支持

---

## 10. 方法论教训

### 10.1 先定判据，再看证据

"日志显示挂上了" ≠ "拦截生效"。整个研究里多次出现"hook 日志打了，但界面上消息照丢"。坚持用最终现象做判据，才没有被中间信号骗过去。

### 10.2 警惕问反了的问题

"为什么开保活有效"这道题问反了。正确问法是"不开保活破坏了什么"。遇到"为什么 X 有效"时，先验证 X 是不是只是没让失效条件成立。

### 10.3 下结论前必须交叉验证

研究中多次出现"看一个 README 就下结论"导致的返工（MaxAdj 假设是最典型的一次）。任何结论至少需要：源码依据 + 运行时证据 + 用户实测，三者印证。

### 10.4 进程边界是架构约束

在应用进程里试图 hook 系统框架的行为，无论代码写得多精巧都做不到。识别"这件事发生在哪个进程"比"用哪个 API"更重要。

### 10.5 别重复造轮子，但也别盲信

参考模块的源码是定位关键 hook 点的钥匙，但它的实现是为通用场景设计的（全局拦截），直接照搬会带来堆积。正确做法是理解原理后按需收窄。

---

## 11. 附录：可复核的证据清单

以下都是公开可复核的，不依赖任何私有资料：

### A. Android framework 源码

- AOSP `frameworks/base/services/core/java/com/android/server/wm/ActivityRecord.java`
  - `addToStopping(boolean, boolean, String)` 方法签名
  - `packageName` / `shortComponentName` / `mActivityComponent` / `info` 字段

### B. 参考模块源码

- `Xposed-Modules-Repo/com.h3110w0r1d.phoenix`（GPL-3.0）
  - `hook/Hook.kt`：`hookAddToStoppingR` 的调用栈白名单
  - `KeepAliveConfig`：keepActivity 默认 false

### C. 运行时检查命令

```bash
# 确认 Activity 架构
adb shell "dumpsys activity activities | grep -oE 'com\\.tencent\\.mobileqq/[^ }]+Activity' | sort -u"

# 确认 hook 在 system 进程生效
adb logcat -d | grep -i '<模块 TAG>'

# 防堆积检查
adb shell "dumpsys meminfo <目标包名> | grep -E 'Activities:|TOTAL PSS'"
```

### D. 设备侧静态分析

- 从设备拉取 `libkernel.so` / `libMSFKernel.so`，用 NDK 反汇编工具分析 dispatcher 到 `DoDeleteMsgs` 的调用关系
- 用 jadx 反编译目标应用 dex，确认 `SplashActivity` 与聊天界面的承载关系

### E. 版本信息

- 目标应用：NT 架构版本（验证版本 9.3.90）
- Android：15（SDK 35）
- 参考模块：Phoenix 0.3.4 / versionCode 19

---

*本文档由开发者根据完整研究过程整理，所有技术结论均可独立复核。*
