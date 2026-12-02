# CarWithin（Android 春风版）

本仓库是 [xmz28/CarWithin](https://github.com/xmz28/CarWithin) 的**二次开发分支**，只维护 Android 端，主线是春风 CFMOTO 仪表的手机投屏（PXC 会话）。

原版是 iOS + Android 双端项目（在同一台 iPhone 上跑本机 CarPlay）。本仓库只保留 Android 端，已移除了上游的 iOS 工程、SwiftPM 包与 iOS 构建文档；需要 iOS 侧请回上游仓库。

- 上游原版：https://github.com/xmz28/CarWithin（AGPL-3.0）
- 本仓库：https://github.com/Judy566/CarWithin
- 包名 `com.xmz28.carwithin`，minSdk 26 / targetSdk 36

[English](README.en.md)

## 做了什么

在原版 Android 端基础上，围绕春风仪表做了这些事：

- **春风 PXC 会话**：手机加入仪表热点，本机监听 10920（视频）/ 10921（媒体）/ 10922（控制），向仪表 10930 探测，仪表反向回连；控制面完成通道选择、身份与 SN 校验，媒体面下发采集配置与开流，视频面按 114 逐帧拉流回 H.264。
- **送帧模型对齐官方**：114 请求进容量 1 的阻塞队列，写帧前才取请求，一帧只回一次；等不到请求就判定仪表已退出投屏，结束会话。
- **面板自动分档**：按仪表自报的采集尺寸区分 5 寸（800 宽）、1024×480 窄屏（25fps / 2.5Mbps）、6.2 寸（1024×516）。
- **本机 CarLife 发送端**：内置 CarLife 明文 3.0 与 OPPO Car+ 4.0（身份证明 + AES）两档，自动探测本机已装的 CarWith / CarLife+ / Car+ / vivo / 荣耀车联并拉起。
- **车把控制**：靠 MediaSession + 系统音量观察者工作，单击切换、三击确认/返回，连击判断窗口默认 140ms，可在设置里调。
- **诊断**：日志按毫秒时间戳落盘（1MB 轮转），关于页可一键导出。

## 安装

从 [Releases](https://github.com/Judy566/CarWithin/releases/latest) 下载 `CarWithin-x.y.z-release.apk` 覆盖安装（同一签名）。首次安装需允许「安装未知应用」。

## 应用内更新

仓库根目录的 `update.json` 是更新元数据，APK 作为 Release 附件：

```json
{
  "versionCode": 57,
  "versionName": "1.0.56",
  "apk": "https://github.com/Judy566/CarWithin/releases/download/v1.0.56/CarWithin-1.0.56-release.apk",
  "sha256": "…",
  "notes": "…",
  "force": false
}
```

客户端对同一条地址依次换三个渠道，前一个失败自动换下一个：

1. `https://raw.githubusercontent.com/...`（直连）
2. `https://gh-proxy.com/https://raw.githubusercontent.com/...`
3. `https://ghproxy.net/https://raw.githubusercontent.com/...`

下载完成后校验 `sha256`，再交给系统安装器。

## 构建

```bash
cd android
./gradlew :app:assembleRelease
# 产物：android/app/build/outputs/apk/release/app-release.apk
```

需要 JDK 17+ 与 Android SDK（compileSdk 37）。签名信息放在 `android/keystore.properties`，本仓库不包含 keystore。

## 许可

AGPL-3.0，见 [LICENSE](LICENSE)。与上游的衍生关系按 AGPL 要求保留；`android/` 内保留 CarNine、KCP、MotoScreen 等第三方声明（见 `android/app/src/main/assets/licenses`）。

## 免责声明

本项目使用车机侧私有协议（PXC / CarLife），仅用于个人设备适配研究。协议可能随固件变化而失效，不同车型、年份、仪表固件的行为未逐一验证。使用风险自负，请勿在骑行中操作。
