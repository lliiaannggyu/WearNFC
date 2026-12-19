# WearNFC（TENG 修改版）

> **原作者（Original author）：[gohj99](https://github.com/gohj99) — 原项目 [gohj99/WearNFC](https://github.com/gohj99/WearNFC)**
> **本修改版维护：TENG**
> 本修改版基于原作者 gohj99 的 WearNFC，与原版一样以 **GNU General Public License v3.0（GPL-3.0）** 开源，详见 [LICENSE](LICENSE)。

WearNFC 是一款适用于 Wear OS 手表的 NFC 卡片管理与模拟应用，包含手表端应用和 Android 手机端应用。用手机读取卡片后保存到手表，再从手机、手表或 Wear OS Tile 切换当前卡片。

English documentation: [README.md](README.md)

## 手表端必须安装的模块

> [!IMPORTANT]
> 手表必须提前安装并正常启用 [`galaxy_watch_nfc_provide`](https://github.com/gohj99/galaxy_watch_nfc_provide/) 模块，WearNFC 才能模拟卡片。该模块属于独立项目，不包含在本仓库中。

请先通过 KernelSU、BakaSU 或其他 Root 管理器在手表上安装并启用该模块，并给手表端 WearNFC 授予 Root 权限。手机端**不需要 Root**。

## 与原版的主要区别

- **通信方式重做**：不再依赖 Wear OS Data Layer / Google Play 服务 / 三星穿戴配对，手机与手表直接局域网互通（手表端前台服务 + HTTP 请求、UDP 自动发现，失败时可手动填写 `IP:端口`）。
- **新增蓝牙通道**：手表端提供 RFCOMM 服务；手机与手表在系统蓝牙中配对后，手机端自动发现已配对手表并通过蓝牙长连接同步，未配对或不可用时自动回退局域网。
- **更多卡片类型**：
  - 支持 4 / 7 / 10 字节 UID 的 NFC-A 卡片；7/10 字节卡片默认按 UID 卡处理，若标签暴露 MIFARE Classic 则也会尝试读取内存块。
  - 支持读取 NDEF 标签（NFC Forum Type 2 与 Type 4，原始 NDEF 消息最大 1022 字节），保存为 `NDEF 标签` 卡片。
- **NDEF 标签模拟**：激活 NDEF 卡片时，手表端 `HostApduService` 按 NFC Forum Type 4 Tag 协议应答读卡器（CC 文件 `E103`、NDEF 文件 `E104`），可用于模拟 NDEF 内容（例如蓝牙配对标签），需要对方设备支持读取 Type 4 NDEF。
- **MIFARE 读取增强**：保留 4 字节 UID 的 MIFARE Classic 1K/4K 内存读取；文本 dump 导入支持 4 / 7 / 10 字节 UID 元数据。
- **界面调整**：手机端连接页与添加卡片页的手表图标改为圆形表盘；卡片上直接显示 UID 与卡片类型；手机端适配 Android 8+（`minSdk 26`）。
- **关于页**：标注“基于原作者 gohj99 的版本，由 TENG 修改”。

## 功能

- 使用手机 NFC 读取卡片，并通过局域网或蓝牙发送到手表。
- 在手表上持久化保存卡片信息和 dump / NDEF 数据。
- 在手机端添加、编辑、删除和切换卡片。
- 在手表端直接读卡添加、切换、恢复原始 NFC 配置。
- 提供 Wear OS Tile，快速切换到下一张已保存的卡片。

## 使用要求

- 一台拥有 NFC、且支持 `galaxy_watch_nfc_provide` 模块的 Wear OS 手表（手表端 `minSdk 30`）。
- 手表已安装并启用该模块，且已向 WearNFC 授予 Root 权限。
- 一台支持 NFC 的 Android 手机（`minSdk 26`，Android 8.0 及以上）。
- 手机与手表连接同一 Wi‑Fi（局域网模式），或已在系统蓝牙中完成配对（蓝牙模式）。
- 不再需要 Google Play 服务或 Wear OS 伴侣连接。

## 支持的卡片与限制

| 卡片 | 支持情况 |
| --- | --- |
| NFC-A，4 字节 UID | 支持；MIFARE Classic 1K/4K 可读取内存块（默认密钥、全零密钥、`A0 A1 A2 A3 A4 A5`） |
| NFC-A，7 / 10 字节 UID | 支持 UID 模拟；若标签暴露 MIFARE Classic 也会尝试读内存，否则只保存 UID |
| NDEF 标签（Type 2 / Type 4） | 读取原始 NDEF 消息（≤1022 字节），手表以 Type 4 NDEF 模拟 |
| 银行卡 / CPU 卡 / DESFire 等 | 不读取/不复制应用数据，最多做 UID 模拟 |

**重要限制**：手表端对普通卡片主要通过 NXP 配置固定 `LA_NFCID1`，因此**只能模拟 UID，不能模拟 MIFARE Classic 的扇区数据与密钥**；门禁只校验 UID 时有机会通过，还要读扇区/密钥认证的则无法通过。NDEF 卡片额外通过 HCE 提供 Type 4 NDEF 应答，但也不是模拟原始 NTAG 的存储页。

卡片 dump 格式：

- MIFARE Classic 1K：1,024 字节（16 扇区 × 4 块 × 16 字节）
- MIFARE Classic 4K：4,096 字节
- NDEF 标签：原始 NDEF 消息字节
- 最多保存卡片：100 张

## 快速开始

### 1. 准备手表

1. 安装并启用 [`galaxy_watch_nfc_provide`](https://github.com/gohj99/galaxy_watch_nfc_provide/) 模块。
2. 在 Root 管理器（KernelSU / BakaSU 等）中向 WearNFC 授予 Root 权限。
3. 安装并打开一次 WearNFC 手表端 APK，确认模拟设置里模块可用。

### 2. 安装手机端

安装手机端 APK 并打开。手机端会优先寻找已配对的蓝牙手表；没有可用蓝牙时自动在同一 Wi‑Fi 下发现手表，也可以在连接页手动填写手表的 `IP:端口`（默认 HTTP 端口 `8765`，UDP 发现端口 `8766`）。

### 3. 添加和使用卡片

1. 手机端点击“添加卡片”，将卡片贴近手机 NFC 感应区域。
2. 读取完成后填写名称、备注和颜色，保存到手表。
3. 点击“设为当前卡片”应用到手表。
4. 在手表应用或 Wear OS Tile 中切换卡片。
5. 选择“原始 NFC”停止模拟并恢复原配置。

## 从源码构建

项目包含 `mobile`、`wear`、`shared` 三个 Gradle 模块，使用 Kotlin、Jetpack Compose；手表端通过 `LanSyncService` 提供局域网与蓝牙同步服务。

```bash
./gradlew :mobile:assembleDebug :wear:assembleDebug :shared:test
```

release 构建支持环境变量指定签名：

```bash
export KEYSTORE_PATH=/path/to/your-release.jks
export KEY_STORE_PASSWORD=...
export ALIAS=...
export KEY_PASSWORD=...
./gradlew :mobile:assembleRelease :wear:assembleRelease
```

请将手机 APK 安装到手机、手表 APK 安装到手表；两端需使用相同的 `applicationId` 和签名。

## 项目结构

```text
mobile/   手机端：NFC 读取、卡片编辑、局域网/蓝牙通信
wear/     手表端：卡片存储、NFC 模块控制、HCE NDEF 模拟、局域网/蓝牙服务、Tile
shared/   共享卡片模型、NDEF/MIFARE 读取器、蓝牙与请求协议
```

手表端使用 DataStore 保存卡片元数据，dump/NDEF 文件保存在应用私有目录 `files/ic/`，NDEF 模拟数据同步到 `files/hce/ndef.bin`。

## 故障排查

### 手机提示 NFC 模块不可用

确认模块已安装启用、WearNFC 已获 Root 授权；如果刚覆盖安装过 WearNFC，请重启一次 Root 管理器再检查它的应用配置。

### 手机无法连接手表

确认两端应用都已打开过；蓝牙模式需要先在系统蓝牙里配对手表；局域网模式需要同一 Wi‑Fi 且允许应用访问局域网，也可以手动填写手表 IP。

### 读取结果只有 UID

卡片不是 MIFARE Classic / NDEF，或扇区使用了未知密钥。

## 开源协议

本项目使用 **GNU General Public License v3.0（GPL-3.0）**，详见 [LICENSE](LICENSE)。

原始项目版权归原作者 [gohj99](https://github.com/gohj99) 所有；本修改版的修改部分由 TENG 维护，同样以 GPL-3.0 发布。
