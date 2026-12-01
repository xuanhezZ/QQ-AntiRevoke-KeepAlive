# NT 架构下 QQ 后台撤回后消息消失的机制分析与精准保活方案

> [!NOTE]
> **AI 辅助声明**：本文由开发者借助人工智能工具整理。技术细节（地址、行号、数值）均来自源码、反汇编和实机日志。结论按证据强度标注为**实证**（多源验证）、**推断**（与证据一致但未直接验证）、**未定**（尚未查清）；没有把握的地方按原样标明，不作定论。

## 摘要

QQ 在 8.9.58 之后改用 NT 架构。老版本没有 `libkernel.so`，删除逻辑全在 Java 层：QAuxiliary 在 Java 层的撤回指令入口调用 `setResult(null)`，让撤回指令不再向下传递，删除命令因此不会执行，原消息得以保留。NT 之后消息删除下沉到 `libkernel.so`，Java 层的这道拦截点不再位于删除链上，管不到删除消息这个动作。

升级后出现反直觉的现象：只把 `adj` 设为 -900、不开 Activity 保活，后台撤回后原消息仍会从界面消失；开启 Activity 保活后，同样的操作下原消息却留在界面上。

排查按实际顺序检验了 11 个猜想——进程优先级、进程冻结、QQ 自杀、`onTrimMemory` 清缓存、前后台标志、V1 native hook、trampoline 状态、灰条语义、回前台拉取、删除函数拦截、Java 吞包——全部推翻或判定不可用。两个关键误判是：QAuxiliary 的 V1 hook 挂载点不在删除消息的调用链上，"hook 已安装"不等于"QQ 没能删掉那条消息"；"没收到"灰条反映的是本地查询失败，而不是服务器下发的撤回指令未到达。

需要分清两件事：被撤回的消息是否留在界面，和原消息有没有被从本地聊天记录库删掉，不是同一个问题。QQ 在前台和后台都会照常把消息从本地聊天记录库删掉；开启保活时消息仍显示，是因为界面没有重建、内存中的旧消息对象继续呈现。至于"墓碑机制让 Activity 在后台休眠"的解释，01:07 的实测并不支持：进程未进入 freezer，收包照常。最后发现 QQ 采用单 Activity 架构，据此在 system_server 层精准 hook `ActivityRecord#addToStopping`，只放行 QQ 的那一个 Activity，实测判据成立且不产生 Activity 堆积。

**关键词**：QQ 防撤回；NT 架构；Activity 生命周期；system_server；Xposed；静态可达性

## 目录

1. [现象与判据](#1-现象与判据)
2. [表述约定](#2-表述约定)
3. [实验对象与资料](#3-实验对象与资料)
4. [逐个推翻：11 个猜想](#4-逐个推翻11-个猜想)
5. [消息为何从界面消失：删除未被阻止，界面未重建](#5-消息为何从界面消失删除未被阻止界面未重建)
6. [关键发现：QQ 是单 Activity 架构](#6-关键发现qq-是单-activity-架构)
7. [方案：在 system_server 精准保活](#7-方案在-system_server-精准保活)
8. [实测结果](#8-实测结果)
9. [尚未查清的问题与局限](#9-尚未查清的问题与局限)
10. [结论](#10-结论)
11. [证据索引](#11-证据索引)

---

## 1. 现象与判据

### 1.1 反常现象

先列出实机观察到的四件事：

1. 前台：被撤回的消息留在界面；
2. 退到后台一段时间再回来：被撤回的消息从界面消失，只剩一条"没收到"灰条；
3. 只把 `oom_score_adj` 设为 -900、不开 Activity 保活，随后撤回：被撤回的消息仍从界面消失；
4. 开启 Activity 保活后执行同样的后台撤回：被撤回的消息留在界面。

第 3 项把进程优先级拉到最高，按常识理应比第 4 项只保住一个 Activity 更可靠，结果却相反。整个排查围绕这个矛盾展开。

### 1.2 唯一判据

早期反复返工，原因是把中间信号当成了结论。`trampoline 装着`、`hook 挂上了`、`getSingleMsg 查到了`，都曾被当作"QQ 没能删掉那条消息"，但被撤回的消息照样从界面消失。"没收到"也曾被误读为服务器下发的撤回指令未到达，追源码后才发现恰好相反。

因此判据只有一条：

> **被撤回的消息是否仍在界面显示。**

灰条文案、本地聊天记录库状态、hook 状态、查询返回值都只是旁证，不构成判据。

### 1.3 两种"消息不可见"不是一回事

不加区分会混淆两条完全不同的因果链：

| | 后台消息消失 | 界面刷新滞后 |
|---|---|---|
| 出现条件 | 未开保活、Activity 进入 stopping | 错误的 native / 前后台标志 hook 的副作用 |
| 消息状态 | 本地查询失败（实证）；原因未定（已删 / 未入库 / 时序竞争） | 消息在本地聊天记录库和进程内存中均存在（实证） |
| 表现 | 回前台查询失败 → "没收到"灰条 | QQ 的消息推送正常，但红点和会话列表不刷新，进入目标会话后才显示新消息 |
| 是否需要本文解决 | 是，这是本文的核心问题 | 否；当时应用在前台，被撤回的消息仍有可能避免被界面移除 |

下文中"消息消失""没收到"均指前一种。后一种的成因尚未查清，本文不作推断。

---

## 2. 表述约定

"防撤回"一词在口语和技术语境里指向不同的事。为避免混淆，本文约定如下，**正文严格照此使用**：

| 说法 | 本文中的确切含义 |
|---|---|
| 防撤回 | 仅作为主题词，指 QQ 的防撤回功能这一研究领域，出现在标题和关键词中；**不作为判断词使用** |
| 消息保留 / 消息消失 | 指判据层面的结果：被撤回的消息是否仍在界面显示。正文一律用这两个词描述现象，**不再说"防撤回正常/失效/生效"** |
| 消息有没有被从本地聊天记录库删掉 | 指机制层面的问题：QQ 收到撤回指令后，是否真的把消息从本地聊天记录库删掉。它与"消息是否留在界面"是两个独立问题，回答其中一个不能推出另一个 |
| 本地聊天记录库 | QQ 存在设备上的聊天记录数据库，不是云端服务器上的库。全文凡说"库""本地库"均指它 |
| 撤回指令 | 服务器下发给 QQ 的撤回命令，以数据包形式推送。文中也写作"撤回包"，不是通知栏通知，也不是 native 层的通知缓存 |
| 通知 | 只出现在"服务器下发的撤回指令"和"通知栏推送"两处明确语境；native 层的那个叫"通知缓存"，删除事件写作"删除消息的事件" |
| 进程内存 | QQ 进程运行时占用的内存，与本地聊天记录库是两个不同的存储位置 |
| 删除消息 | QQ 收到撤回指令后，由 `libkernel.so` 的 `DoDeleteMsgs` 把消息从本地聊天记录库删掉。这是实际发生的动作，下文直接称"删除消息" |
| 从界面移除 | AIO 的 ViewModel 从内存 `MsgList` 中移除某个消息对象，应用层 UI 动作。与"删除消息"是两回事，不可混称 |
| NT kernel | 特指 QQ 的 `libkernel.so`，不是 Linux 内核。文中"内核未调用某方法"一律指前者 |
| 拦截成功 / 拦截生效 | 仅指 QQ 没能删掉那条消息 |
| 判据成立 | 指被撤回的消息仍在界面显示 |

对照起来看更清楚：本案例中，**QQ 一直照常删消息，但开保活时消息仍留在界面**——这正说明两个问题必须分开回答。

---

## 3. 实验对象与资料

| 模块 | 版本 | 在排查中的作用 |
|---|---|---|
| QAuxiliary | 1.6.1.r3078 | 主要对象。三层 hook 均在此：V1 native（`libkernel.so` AOB hook）、V2 Java（`onMsfPush`）、Legacy Java（老架构门面入口）。灰条来源、V1 AOB 失败、查询失败，来自源码通读与日志抓取 |
| Phoenix | 0.3.4 (19) | 对照组。A/B 对照的关键变量；`addToStopping` 切入点取自其源码 |
| TCQT | 4.0.1.r660 | 参考。纯 Java `onMsfPush` 改写 msgSeq，无 native，仅挂 MAIN 进程 |
| QFun | 1.3.5 | 参考。纯 Java `onMsfPush` 抹包，无 so 层兜底 |
| ModQQ | — | 中途的实验台。其日志 tag 被硬编码为 `"QAuxv"`，曾造成日志归属误判 |

资料来源：`RevokeMsgHook.java` 全文 989 行通读；设备真 so `libkernel.so`（55,505,744 字节）与 `libMSFKernel.so`（8,489,864 字节）反汇编；296,122 行 logcat；`dumpsys`、`/proc/<pid>/cgroup`；以及用户实机实测。**实测优先于推断**，这一原则贯穿全文。

---

## 4. 逐个推翻：11 个猜想

按实际排查顺序记录。每条包括当时的假设、检验方法与结论。

### 4.1 进程优先级

**假设**：Phoenix 修改 `ProcessRecord.maxAdj`，用户设为 -900，进程不易被杀，因此能保住消息。

**检验与结论**：用户实测 -900 无效。源码显示 `maxAdj` 只是 OomAdjuster 计算时的上限，并非 `oom_score_adj` 本身，手填值会被周期性重算覆盖。用户是手动打开 keepActivity 之后，才观察到消息保留。仅凭 README 下结论，是这次返工的起点。

### 4.2 进程冻结

**假设**：后台进程被 cgroup freezer 冻结，Java 回调停止执行，导致撤回处理无法完成。

**检验与结论**：后台挂 36 分钟持续捕获 `MSF:WakeLock:MsgPush` 的 ACQ→REL；`/proc/<pid>/cgroup` 显示 `cpu=/foreground`，设备未进入 Doze，QQ 一直在接收消息推送包。另有一处经用户纠正：冻结时收包、native 回调、日志会同时停止，日志为空是预期现象，不能据此推断没有撤回事件。

### 4.3 QQ 自身后台自杀

**假设**：`ProcessExitManager` 在空闲检查后调用 `killProcess`，进程被杀导致撤回处理中断。

**检验与结论**：代码存在，但 `AppRuntime.isProcessIdle()` 基类恒返回 false，配置开关默认关闭，设备日志零命中。机制存在，但未启用。

### 4.4 `onTrimMemory` 清理消息缓存

**假设**：`onTrimMemory` 清理消息缓存，导致 `getSingleMsg` 查询本地记录失败。

**检验与结论**：调用栈终点为 `SkinEngine.releasePreloadDrawableCache`，清理对象是皮肤预加载的 drawable，与消息数据无关；其反射的 `mNinePatch` 字段在新版 Android 上已不存在，还会抛出异常。

### 4.5 前后台状态标志

**假设**：QQ 的 NT kernel（`libkernel.so`）读取 Java 侧的前后台标志来判断状态，hook 掉这些标志就能改变判断结果。

**检验与结论**：三种试法均未奏效。hook `isApplicationForeground()` 返回值完全空转——QQ 的 NT kernel 并未调用该方法；hook `Foreground.onStop` 使计数不归零，产生副作用——QQ 的消息推送正常，但红点与会话列表不刷新，进入目标会话才显示新消息，因为 `isCurrentProcessForeground()` 由同一计数驱动，被一并改变；强制 `isBackgroundStop=false` 导致同类副作用。这些状态属下游事件，传到应用层时窗口管理层已完成 stopping 标记。拦截下游无效，且会破坏共享状态。

### 4.6 V1 native hook 能否阻止删除消息

**假设**：QAuxiliary 的 V1 hook（`RecallC2cSysMsg` / `RecallGroupSysMsg`）安装后即可阻止 QQ 删掉原消息。

**静态检验（实证）**：设备原生库 ELF 含 9 个 phdr，LOAD#0 为 `off=0 va=0 filesz=memsz=0x3396f80 flags=5(RX)`，RVA 等于文件偏移；C2C 特征码唯一命中 `0x22e04d0`，向前 0x3c 为 `0x22e0494`，机器码 `a9ba7bfd`（`stp x29,x30,[sp,#-imm]!`）；群聊特征码唯一命中 `0x22e2270`，向前 0x44 为 `0x22e222c`，为同一条指令；校验式 `(inst & 0xFFC07FFF) == 0xA9807BFD`。特征码命中位置、固定偏移和校验式三项在静态层面全部成立。

**运行时异常（实证）**：296,122 行日志中仅三条 AobScan error，位于同一时刻同一线程，分别报告初始化失败与两个目标的 validator 失败。校验失败时间（20:46:42.428）早于 `libkernel.so Load ok`（20:46:42.841），一度被视作矛盾；实际是 `do_dlopen` 回调在 dlopen 已执行、库已映射但尚未返回时触发，而 `Load ok` 由 Java 层返回后才打印。

**删除消息这条链的分析（实证）**：`0x22e0494` 内部仅调用通知缓存辅助函数 `0x22d04d0`；从 dispatcher `0x22cf198`、`0x22e0494` 或该辅助函数到 `DoDeleteMsgs 0x22ca66c`，静态 BL 图可达路径数为 0。删消息这个动作由 `msg_recall_mgr` 的任务工作线程经间接调用执行，静态分析无法追踪。这两个 hook 点不在删消息的调用链上——这是目前证据下对"QA 输出了灰条、原消息仍从界面消失"的解释，与特征码是否命中无关。

### 4.7 trampoline 存在是否意味着消息没被删掉

**假设**：trampoline 完整即表示 QQ 没能删掉那条消息。

**检验与结论**：实时对照测试（发送消息后撤回，全程抓取日志与 trampoline）中，被撤回的消息仍从界面消失，新增两条"没收到"灰条（msgSeq 6201、6202）；同期 C2C 与群聊的 trampoline 字节从 01:02 到 01:18 完全未变。**trampoline 存在不等于消息没被删掉**。被 hook 的两个函数只处理撤回系统消息（解析 MsgBody、插入原生灰条），并非执行删消息的函数。顺带说明：该次测试时保活处于关闭状态，此前的推理冲突由此消除。

### 4.8 "没收到"的含义

追 `onRecallSysMsgForNT`（L661-800）即可确认：L697 调用 `getSingleMsg` 查询本地记录；L711 查到且非灰条时显示"尝试撤回"；L718/761 查到已是灰条时直接返回；**L726/772 查询失败时显示"没收到"**，L788 写入灰条。源码注释 L694-696 说明另外两个查询接口分别返回空列表与不回调。**"没收到"表示本地查询失败，不表示服务器下发的撤回指令未到达。** msgSeq 来自服务器下发的撤回指令本身，即使原文已不在本地，定位用的 seq 仍准确——定位靠报文，还原靠本地库。

### 4.9 回前台拉取是否导致消息消失

**假设**：回前台时主动拉取历史消息，覆盖了本地消息列表的显示状态，导致原消息从界面消失。

**检验与结论**：四路均已排查。QAuxiliary 的触发源只有被动解析与原生回调，自身不主动拉取；`ChatsListVM.onResume()`（L591）仅调用 `helper.k()` 做 UI 状态重放，会话列表拉取位于 `onKernelInitComplete`（L569-571）；`AIOMsgListVM.handleIntent()`（L738-786）的 `loadFirstPage` 是本地库查询，普通回前台走 `OnNewIntent`（L1457），只读导航参数、不触发加载；QQ 的消息推送下发链无前后台判断，前台恢复也不重放缓存推送。**消息从界面消失发生在后台处理撤回指令时，回前台只是呈现结果。**

### 4.10 直接拦住删消息 / Java 层吞包

**拦截 `DoDeleteMsgs 0x22ca66c`（实证）**：全代码段扫描确认该函数仅三处 BL 调用者，均在 `msg_recall_mgr.cc`——`0x22c9f20`（发送方撤回）、`0x22cc650`（任务回调）、`0x22dcf70`（拍一拍撤回），无用户手动删除调用者，为撤回专用。但其特征码在另一份 so 上零命中，不跨版本，且会阻止发送方自身的本地删除。将其替换为空函数后观察到副作用：**QQ 的消息推送与界面推送正常，但前台 UI 未及时刷新——红点与会话列表不变，进入目标会话后才显示新消息**；当时应用在前台，判据仍然成立，问题出在 UI 刷新。此现象的成因尚未查清，改动已回滚。此路不可用。

**Java 层 `onMsfPush` 吞包（实证）**：在实验模块上完成编译装机，被撤回的消息仍从界面消失。前期研究曾将其视为从源头解决问题的方案，实机结果推翻了这一判断。

### 4.11 三条一次性排除项

- **版本码分支**：`GetLongVersionCode()` 取自真实 `PackageInfo.longVersionCode`，设备值约 16070，远超阈值 11650，分支选择正确；
- **特征码版本失配**：静态命中的 RVA 与日志地址一致；
- **ModQQ 抢跑 hook**：用户反证，未安装该模块时消息从界面消失同样发生。

### 4.12 小结

11 个猜想的失败方式归为四类：把中间信号当作结论（4.7、4.8）、把结果当作原因（4.9，回前台只是看到结果，并非消息消失发生的时刻）、拦截层级错误或方案不可用（4.1、4.5、4.6、4.10）、机制存在但未启用或与目标无关（4.2、4.3、4.4）。另有 3 条一次性排除项（4.11）。

---

## 5. 消息为何从界面消失：删除未被阻止，界面未重建

### 5.1 先回答"是否因墓碑机制导致 Activity 在后台休眠"

不是。这一解释在排查中反复出现，但实测不支持。01:07 的实测记录显示：

- `/proc/<pid>/cgroup` 为 cpu=/foreground、cpuset=/l-foreground、memory=/apps/com.tencent.mobileqq，`mWakefulness=Awake`，设备未 Doze——**进程未进入 freezer**；
- Activity 确实为 `state=STOPPED, mAppStopped=true`，但进程 `rssProcState=0`(TOP)。Activity 进入 stopping 与进程被冻结是两件事，前者发生了，后者没有；
- `MSF:WakeLock:MsgPush` 每秒级 ACQ→REL，收包未停；
- trampoline 从 01:02 到 01:07 字节未变。

另有一处经用户纠正：不能根据"logcat 中没有撤回日志"推断"没有撤回事件"。因此本步骤能确定的只有两点：进程冻结不成立；Activity 进入 stopping 属实。

### 5.2 两个问题要分开回答

4.6 已说明：V1 hook 的两个挂载点不在删消息的调用链上，删消息由 `msg_recall_mgr` 的任务工作线程执行。**QQ 在前台和后台都会照常把消息从本地聊天记录库删掉，V1 hook 从未阻止过这件事。**

那为什么开保活时消息还在？不是因为消息没被删，而是界面没有重建：

- **不开保活**：Activity 进入 stopping → AIO 销毁 → 回前台重建 → `loadFirstPage` 查询本地库 → 查询失败 → 被撤回的消息从界面消失；
- **开保活**：`addToStopping` 被拦截 → AIO 不销毁 → 回前台不查询本地库 → 复用内存中的 MsgList → 被撤回的消息留在界面。

保活既未改变 hook 的状态，也没能阻止 QQ 删消息。它只是让界面不重建、不重新查询，于是内存中的旧消息对象继续显示。

### 5.3 哪些是实证，哪些尚未确定

- **实证**（多源验证）：QQ 照常删消息；不开保活时界面重建并查询；回前台不拉取网络消息、只读本地库；"没收到"灰条等于查询失败；开保活时判据成立且无 Activity 堆积。
- **推断**（与证据一致但未直接验证）：前台与保活态下界面持有内存消息列表，因而继续显示旧对象——未做内存 dump 直接证实；"界面重建 → 查询 → 查询失败"各环节的完整时序未逐一验证。
- **未定**：`getSingleMsg` 查询失败的确切原因（已删除 / 未入库 / 删除与异步回调的时序竞争，三者未区分）；保活态下 AIO 仍订阅 `OnDeleteMsg`，按源码收到删除消息的事件即会执行界面移除，但实测消息未从界面消失——删除事件为何未到达 AIO 订阅者，仍未闭合。

---

## 6. 关键发现：QQ 是单 Activity 架构

用 `dumpsys activity activities`、`dumpsys window` 与截图交叉验证（实证）：整个 QQ 只有**一个** Activity——`com.tencent.mobileqq/.activity.SplashActivity`，没有 AIOActivity 或 ChatActivity 实例。

排查中曾出现一处矛盾：系统转储显示的是 SplashActivity，而用户当时处于聊天界面，一度怀疑转储有误。交叉验证后确认转储无误——聊天界面是壳 Activity 内的 Fragment/View 切换，所谓"AIO 销毁"实为壳内视图被替换，并非 Activity 被销毁（此为推断，未反编译 Fragment 管理代码直接证实）。

**意义**：需要阻止进入 stopping 的只有这一个 Activity，且其为单实例，天然不会堆积。Phoenix 以调用栈白名单全局拦截所有应用的 stopping 转换，实测滞留 **241 个 Activity、29,213 个 View，PSS 达 2,328,186 KB（约 2.3GB）**；而真正需要保留的只是一个 ViewModel 中的内存消息列表。

---

## 7. 方案：在 system_server 精准保活

### 7.1 切入点对比

| 切入点 | 结论 |
|---|---|
| `DoDeleteMsgs` | 会阻止发送方本地删除，特征码不跨版本 |
| dispatcher / 枢纽函数 / `0x22e0494` | 不在删消息的调用链上 |
| Java `onMsfPush` 吞包 | 实测无效 |
| 前后台状态标志 | 空转或破坏界面调度 |
| adj 参数 | 被周期性重算覆盖 |
| **`ActivityRecord.addToStopping`** | **从源头拦截 Activity 进入 stopping，可精确控制范围** |

`addToStopping` 是 Activity 进入 stopping 的总闸门，位于 system_server 的 WM 层，AOSP 签名为 `void addToStopping(boolean, boolean, String)`；在 before hook 中将 `param.result` 置为 null 即可跳过这次状态转换。

### 7.2 为什么 -900 无效、此方案能让判据成立

需区分两条独立的线：

- **进程优先级**：手填 adj 是直接写值，会被 OomAdjuster 重算覆盖；而"存在可见 Activity"是 OomAdjuster 计算 adj 的输入，拦截 stopping 后每次重算都得到前台级结果；
- **界面状态**：拦截 stopping 后聊天视图不重建，从而不查询本地库，被撤回的消息得以保留。

判据取决于后者。进程存活但界面重建时，被撤回的消息仍会消失。

### 7.3 实现

单类约 40 行有效代码：

```kotlin
if (lp.packageName != "android") return
val ar = XposedHelpers.findClass("com.android.server.wm.ActivityRecord", lp.classLoader)
XposedBridge.hookAllMethods(ar, "addToStopping", object : XC_MethodHook() {
    override fun beforeHookedMethod(p: MethodHookParam) {
        val r = p.thisObject ?: return
        if (XposedHelpers.getObjectField(r, "packageName") != QQ) return
        val n = XposedHelpers.getObjectField(r, "shortComponentName") as? String ?: return
        if (n.replace("/.", ".") == KEEP) p.result = null
    }
})
```

- **进程边界**：`ActivityRecord` 是 system_server 私有类，模块必须注入 system_server（LSPosed 勾选"系统框架"）；在 QQ 进程内无法实现，这是进程边界约束，而非实现技巧问题；
- **精确匹配**：读取 AOSP 字段 `packageName` 与 `shortComponentName`，只匹配 QQ 包名与这一个 Activity，其他应用的 Activity 一律放行——这是与 Phoenix 全局拦截的本质区别；
- **稳健性**：全程异常兜底，字段读取失败即放行，避免 system_server 异常导致软重启；组件名两种写法均兼容；日志默认关闭，仅当系统属性 `qqaiokeep.log` 为 1 时输出；Manifest 静态声明作用域仅为系统框架。

---

## 8. 实测结果

- **`addToStopping` hook 确实命中（实证）**：日志出现 `(system)[com.ModQQ.Keep,...] skip stopping: com.tencent.mobileqq/.activity.SplashActivity`，进程标识为 system，说明模块的拦截逻辑运行于 system_server；
- **判据成立（实证）**：退到后台后执行撤回，被撤回的消息仍在界面显示；
- **无堆积（实证）**：以 30 秒间隔采样，系统层 ActivityRecord 去重数恒为 1，进程内 Activity 数稳定在 5，PSS 基本持平。

---

## 9. 尚未查清的问题与局限

### 9.1 尚未查清

1. `getSingleMsg` 查询失败的确切原因：记录已删除、尚未入库，还是删除与异步回调的时序竞争，三者未区分；
2. 删消息这个动作最上游的触发函数：`DoDeleteMsgs` 由任务工作线程间接调用，上游入口未定位；
3. 拦截 `DoDeleteMsgs` 为何造成"收包正常但界面不刷新"；
4. "前台界面持有内存消息列表"这一解释，未做内存 dump 直接证实。

### 9.2 局限

- MSF 层部分数据来自 9.3.85 的反编译，设备为 9.3.65 降级安装；方向可信，但具体数值不可视为设备定值；
- 仅在 Android 15 + QQ 9.3.90 上验证；换版本需重新核对 `ActivityRecord` 的方法签名与字段名；
- QQ 持续处于前台态，可能影响系统通知栏推送并略增内存；观测到 SurfaceFlinger 刷屏但暂无功能影响，有待长期观察。

### 9.3 方法论小结

- 判据应先于机制分析确立，中间信号不构成证据；
- Activity 的 STOPPED 状态与进程的 freezer 冻结状态不同，不可混为一谈；
- 判断消息有没有被删只能回到判据：界面上消息仍在，不等于 QQ 没删；
- 代码存在不等于正在运行；
- 先确认事件发生在哪个进程，再选择 API。

---

## 10. 结论

NT 架构把删消息的动作下沉到 native 层，V1 hook 的挂载点不在删消息的调用链上，因此 V1 hook 从未阻止过 QQ 删消息。"墓碑冻结导致 Activity 休眠"的解释未获 01:07 实测支持：Activity 虽进入 STOPPED，进程并未冻结，收包照常。消息是否留在界面，取决于回前台时界面是否重建、是否重新查询本地库——这一区分中，"界面不查询"为实证，"复用内存消息列表"与完整时序为推断，"查询失败的原因"以及"保活态下删除事件为何未使 AIO 从界面移除消息"仍未确定。利用 QQ 单 Activity 架构，在 system_server 层按包名与组件名精准拦截 `addToStopping`，可在不堆积 Activity 的前提下满足判据。

---

## 11. 证据索引

- **源码**：QAuxiliary `RevokeMsgHook.java`（hook 点 L258-261、原生回调 L637-659、灰条逻辑 L661-800、查询调用 L697、失败分支 L726/772、灰条写入 L788）；Phoenix 的 `addToStopping` hook；
- **反汇编**：设备真 `libkernel.so` — dispatcher `0x22cf198`、hook 目标 `0x22e0494` / `0x22e222c`、枢纽函数 `0x22d04d0`、删消息函数 `0x22ca66c` 及三个调用者 `0x22c9f20` / `0x22cc650` / `0x22dcf70`；设备真 `libMSFKernel.so` — 前后台 JNI `0x32e8d8` / `0x32e930`、C++ 实现 `0x33b5c8` / `0x33b6cc`、状态标志 `0x807588` / `0x807590`；
- **运行时**：296,122 行日志中的三条 AobScan error；`MSF:WakeLock:MsgPush`；`dumpsys` 与资源采样；实时对照的 msgSeq 6201、6202 及 trampoline dump；
- **参考**：AOSP `frameworks/base/services/core/java/com/android/server/wm/ActivityRecord.java` —— `addToStopping` 签名与 `packageName`、`shortComponentName` 字段。

---

*XuanhezZ 整理，仅供学习研究。关键 hook 点来自不死鸟（Phoenix）：https://github.com/Xposed-Modules-Repo/com.h3110w0r1d.phoenix*
