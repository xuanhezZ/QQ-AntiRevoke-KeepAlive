# 技术档案：防撤回为何在后台失效

> [!NOTE]
> **AI 辅助声明**：本文由开发者借助人工智能工具整理，全部技术结论均经人工复核与实机验证。

> 一次完整排障的记录：从现象出发，逐一证伪，定位根因，给出最小干预方案。
> 结论均可由公开源码、反编译结果与运行时日志复核。全文署名 XuanhezZ。

## 1. 判据

唯一判据：**界面上那条消息还在不在。**

灰条、数据库、hook 日志、`getSingleMsg` 结果都不是判据——它们只是中间信号。这个判据挡住了无数次"日志显示挂上了所以成功了"的误判。

## 2. 架构分水岭

| | 老架构（8.9.58） | NT 架构（9.3.90） |
|---|---|---|
| 标志 | 无 `libkernel.so` | 有 `libkernel.so` / `libMSFKernel.so` |
| 删除位置 | Java 层全链路 | native 层 `DoDeleteMsgs → MsgDbMgr` 物理 DELETE |
| 删除链 | `handleRevokedNotifyAndNotify → A2 → l → m → b.A → removeMsgByUniseq` | `native_onMsfPush → dispatcher → msg_recall_mgr task worker → DoDeleteMsgs` |
| Legacy Java hook | 门面 `setResult(null)` 吞撤回 → 有效 | 死代码（`handleRevokedNotifyAndNotify` 设备零命中） |
| V1 native hook | 不存在 | callback 空、AOB 随版本失配 → 挂不上或不拦删 |
| V2 onMsfPush | 不存在 | 只出灰条，不拦删 |

**NT 后失效的根因**：删除跑到 Java hook 够不着的 native 层，三层 hook 全失效。

**前台为何没事**：消息已删，但前台界面仍持有内存消息列表。只要界面不重建，用户就看不见删除结果。

## 3. 那个问反了的问题

最初的困惑：**"为什么开 Activity 保活后防撤回不失效，只调 adj=-900 没用？"**

走了许多弯路后意识到——**问题问反了**。它隐含"保活做了某个主动保护动作"的错误前提。真相是：防撤回本该生效，是"不开保活"让失效条件成立。保活没做好事，只是没让破坏发生。

```
不开保活 → Activity 进 stopping → 界面销毁 → 回前台重建 → loadFirstPage 查库
        → 消息已被删 → 查不到 → "没收到"

开保活 → addToStopping 被拦 → 界面不销毁 → 回前台复用内存 MsgList
       → 不查库 → 消息还在
```

**教训**：遇到"为什么 X 有效"，先验证 X 是不是只是没让失效条件成立。

## 4. 被证伪的假设

| 假设 | 证伪依据 |
|---|---|
| MaxAdj / oom_adj | 实测 adj=-900 无效；该模块 MaxAdj 配置默认关。手动设值会被 OomAdjuster 重算覆盖 |
| 进程冻结 freezer | 抓日志：后台照常收包，freezing 列表无目标；实测后台 36 分钟仍收包 |
| 应用自杀机制 | 确有 `ProcessExitManager` 定时 idle → killProcess，但 `isProcessIdle()` 基类恒 false、开关默认关、设备零日志 |
| onTrimMemory 清缓存 | 栈是 `SkinEngine.releasePreloadDrawableCache`（皮肤 drawable UI 缓存），与消息无关 |
| 前后台标志 hook | hook `isApplicationForeground()` 空转；hook `Foreground.onStop` 让 count 不归零 → UI 不刷新副作用；强制 `isBackgroundStop=false` 破坏调度 |
| native 删除链 hook | 设备真 so 静态 BL 图：dispatcher 到 `DoDeleteMsgs` 零条可达路径；直接 hook `DoDeleteMsgs` 误伤发送方且特征码零命中 |
| Java 吞包 setResult(null) | V2 编译装机成功，实测撤回照样发生 |

## 5. 决定性发现：单 Activity 架构

XuanhezZ 打开聊天界面后，用 `dumpsys activity activities` + `dumpsys window` + 截图交叉验证：整个应用**只有一个 Activity**——`com.tencent.mobileqq/.activity.SplashActivity`。聊天界面是它内部的 Fragment/View 切换。

所谓"AIO 销毁"实质是壳内部视图被换掉，不是 Activity 销毁。

**这对方案是决定性好消息**：只需保住这一个 Activity；它单实例、天然不堆积。

## 6. 根因链条

```
撤回包下发（后台照常收包）
  → V2 onMsfPush 出灰条（灰条唯一来源）
  → native msg_recall_mgr task worker → DoDeleteMsgs 物理删除
  → 数据库中消息已不存在
  ├─ 界面未销毁（前台/开保活）→ 内存 MsgList 仍在 → 消息照常显示
  └─ 界面被销毁（后台/不开保活）→ 回前台重建查库 → 查空 → "没收到"
```

**结论**：失效发生在"界面重建那一刻的查库"，不在撤回包到达那一刻。

## 7. 为什么是 addToStopping

| 切入点 | 问题 |
|---|---|
| native `DoDeleteMsgs` | 误伤发送方、特征码零命中、跨版本不可用 |
| native dispatcher / hub | 不在删除链上，拦了也删 |
| Java `onMsfPush` 吞包 | 实测无效 |
| `isBackgroundStop` / GuardManager | 空转或破坏 UI 调度 |
| oom_adj | 手动设值被重算覆盖 |
| **`ActivityRecord.addToStopping`** | **源头拦截，精确可控** |

`addToStopping` 是 Activity 进 stopping 的总闸门（AOSP 签名 `void addToStopping(boolean, boolean, String)`），before hook 里 `param.result = null` 即可跳过。比在应用进程拦下游事件早一层——事件传到 `Foreground.onStop` 时 WM 层早已标记 stopping。

**进程边界是硬约束**：`ActivityRecord` 是 system_server 私有类，模块必须注入 system_server（LSPosed 勾"系统框架"）。只勾目标应用等于白装。

**精确匹配避免堆积**：参考方案用调用栈白名单（`makeInvisible`/`completePause`）全局拦截所有应用，会堆积。本模块读 Android 15 AOSP 字段 `packageName` + `shortComponentName`，只匹配目标及目标 Activity，其余一律放行。

## 8. 实现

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

要点：全程 `runCatching` 兜底（system_server 抛异常可能软重启，读字段失败就放行）；`shortComponentName` 兼容 `pkg/.activity.X` 与全类名；日志默认关闭，反射读系统属性 `qqaiokeep.log` 才输出。

## 9. 验证

- **hook 生效**：logcat 出现 `(system)[com.ModQQ.Keep,...] skip stopping: com.tencent.mobileqq/.activity.SplashActivity`——进程是 system 而非应用，证明挂在 system_server
- **功能**：判据通过，退后台撤回后消息仍在
- **防堆积**：30 秒间隔采样，系统层 ActivityRecord 去重恒为 1，进程内 Activities 5→5，PSS 基本持平

## 10. 方法论

1. **判据先行**：日志挂上 ≠ 拦截生效
2. **警惕问反的问题**：见第 3 节
3. **交叉验证**：任何结论至少源码依据 + 运行时证据 + 实测三方印证（MaxAdj 假设就是看 README 就下结论的返工典型）
4. **进程边界优先**：识别"发生在哪个进程"比"用哪个 API"更重要
5. **参考但不盲信**：读参考模块源码拿到钥匙，但全局拦截需按需收窄

## 11. 可复核证据

- AOSP `frameworks/base/.../ActivityRecord.java`：`addToStopping` 签名与字段
- `Xposed-Modules-Repo/com.h3110w0r1d.phoenix`（GPL-3.0）：`hookAddToStoppingR`、`KeepAliveConfig` 默认值
- 运行时：`dumpsys activity activities` 确认 Activity 架构；`dumpsys meminfo` 查防堆积；`logcat` 确认 hook 命中
- 静态：从设备拉 `libkernel.so` 反汇编追 dispatcher 到 `DoDeleteMsgs`；jadx 反编译 dex 确认 Activity 承载关系

---

*XuanhezZ 整理，仅供学习研究。项目主页：https://github.com/XuanhezZ/QQ-AntiRevoke-KeepAlive*
