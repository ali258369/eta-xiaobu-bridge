# Eta 小布桥接插件 v0.3.3 — 部署交接包（一页速览）

**是什么**：让「小布语音助手」和「Eta」协同工作的 LSPosed 桥接插件（`com.eta.xiaobu.bridge`）。
小布照常处理系统类指令；发消息 / 打开应用+操作 / 其他类指令自动转交 Eta 执行（角色会话作答 + 悬浮助手自动填字发送）。

## 包里有什么

| 文件 | 说明 |
|---|---|
| `小布桥接插件-v0.3.3.apk` | 本次构建的 APK（versionName 0.3.3 / versionCode 7） |
| `部署说明.md` | 另一台设备上「说部署」时 AI 照此执行的完整步骤与验收 |
| `一键部署.sh` | 一键部署脚本（幂等，root sh）：包检查 → 装 APK → 追加无障碍 → LSPosed 提示 → 重载小布 → 打印验收 |
| `更新记录-v0.3.3.md` | v0.3.0 → 0.3.3 的全部改动、签名说明与验证记录 |
| `开发日志.md` / `适配日志.md` | 历史日志（v0.1 → v0.3.0）与适配要点 |
| `logs/` | 第 1~20 轮 e2e 实测记录 + 设置页截图（0.3.0 时代） |

## 0.3.3 相对 0.3.0 的关键变化

1. **Eta 接管轮次不再让小布「思考中」收不掉**：保留 `chain.proceed()`，靠「回答卡片丢弃 + 播报拦截 + 外跳拦截」三件套压制小布。
2. **播报拦截恢复但只拦 Eta 接管窗口**：`isEtaOwned()` 的 120s 内挡掉小布自己的 TTS；窗口外小布正常朗读、桥接播报 Eta 回答照常。
3. **每条小布任务新建一条会话**（`xiaobu-persona-*`，标题取指令前 20 字），不再复用固定会话；由 DB 触发器自动归入「小布桥接对话」项目。
4. **`app` 路由改归 Eta**（原来归小布，导致「打开微信给联系人说下班了」被小布自己答成「微信版本过低」）。

## 怎么用（三步）

1. 解压到设备（如 `/data/local/tmp/eta/`），root 下执行：`sh 一键部署.sh`
2. 打开 LSPosed 管理器 → 模块 → 启用「Eta 小布桥接插件」，作用域勾选 `com.heytap.speechassist` 与 `io.github.mangi.eta.coexist`；然后**手动把 Eta 从最近任务划掉重开一次**。
3. 验收：小布发「打开微信给联系人说下班了」→ 应由 Eta 接手执行（小布不出卡片、不播报、不自己拉起微信）；Eta 跑完后在 **项目 → 小布桥接对话** 里能看到新会话。

> 硬性约束：部署脚本只 `force-stop` 小布，**绝不碰 Eta**；不重启设备；不改 All In 网关；不写 LSPosed 配置库。
> **签名约束：Eta / 小布本体的签名禁止修改**；本插件自 v0.3.1 起用固定 debug key，可 `pm install -r` 原地覆盖升级（LSPosed 作用域不丢）。

## 关键校验

- 安装版本：`dumpsys package com.eta.xiaobu.bridge | grep versionName` → `0.3.3`
- 无障碍：`settings get secure enabled_accessibility_services` 含 `com.eta.xiaobu.bridge/com.eta.xiaobu.bridge.BridgeAccessibilityService`，原服务保留
- 设置：`content query --uri content://com.eta.xiaobu.bridge.settings` → `message / appaction / other / app = eta`，其余 `xiaobu`
- 日志：`logcat -d -s EtaXiaoBuBridge` → `installXiaoBu`、`hooked DataCenter.t`、`suppress xiaobu bean`、`suppress xiaobu speech`、`block xiaobu startActivity`

## 限制提示

小布 / Eta 混淆类名为当前版本（小布 13.5.2 / Eta 4.8.1-coexist）适配，升级后可能需重编；Eta 侧新逻辑需 Eta 重启进程后生效。

## 仓库内容与 APK 获取说明

- 仓库存档：**文档、部署脚本、e2e 日志、校验和，以及部分 Kotlin / 配置 / 资源源码**（`app/`、`gradle/` 目录）。
- 源码完整性说明（已验证）：
  - 已入库 Kotlin：`AccessibilityGuard.kt`、`BridgeAccessibilityService.kt`、`EtaAgentClient.kt`、`FillSendReceiver.kt`、`MainActivity.kt`、`OverlayService.kt`、`SettingsProvider.kt`；并已入库 Manifest、资源布局、Xposed 模块元数据与 Gradle 构建配置。
  - **未入库**：`BridgeModule.kt`（核心 Hook 模块，约 112KB，超出当前 GitHub 连接器单文件文本上限，无法经该通道整体提交）；3 个 `.bak-preTTS*` 旧备份、`archive/` 未验证草稿、`gradle-wrapper.jar`、两个 APK 均为二进制或废弃副本，未入库。
  - 因此仓库内源码为**部分归档，不能独立编译**；如需完整可编译工程，请用本地 `git push`（带凭据），或在 GitHub 网页手动上传完整源码压缩包。
- APK：`小布桥接插件-v0.3.3.apk`，12,198,033 字节。
  - 下载链接：https://aka.doubaocdn.com/s/LpHHlQUQJF
  - SHA-256：`c570a41f66984e80d26b94e32ada21a58bd7790c4de90c4464c0aa8e098bbb63`
  - MD5：`3c16b99c9acb1b6236538a1c80e0814c`
  - 链接为临时附件地址，可能过期；安装前请按上面的校验和核对一致再安装。
