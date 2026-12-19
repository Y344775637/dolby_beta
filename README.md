# Dolby 本地黑胶模块

网易云音乐 LSPosed 模块，基于杜比大喇叭衍生修改。

- **安装包名**：`com.dolby.dlb`
- **项目地址**：https://github.com/Y344775637/dolby_beta

## 功能说明

### 本地会员与装扮权益

- 本地注入黑胶、SVIP、音乐包等会员权益字段（字段规则参考UnblockNeteaseMusic的本地 SVIP 实现）。
- 装扮中心皮肤列表、详情、下载地址的会员标记清理，支持已下载主题的切换。
- 主题选择写入后恢复正确的会员类型标记，并阻止冷启动自动回退到默认主题。
<img width="1200" height="2670" alt="2be102f6595e732edd81de2447d6b2bd" src="https://github.com/user-attachments/assets/551c57ae-9048-426c-b905-b5d405c39121" />
<img width="1200" height="2670" alt="d29a3d20906e1cc32edf2ec1945342af" src="https://github.com/user-attachments/assets/0f22fef2-18d6-48d2-b529-0e368768837d" />

### 持久化

- 音质：按移动网络/WiFi 分别保留 `playQuality`、`wifiPlayQuality`，并保护下载音质和付费音质档位不被启动时自动降档。
- 音效：启动时若宿主调用重置逻辑，备份并恢复 `audio_effect` 偏好；已实测外放音效冷启动保持。
- 装扮：已下载的自定义主题冷启动保持。
<img width="1200" height="2670" alt="901e80988945d10de1bc4ffc291bc7a4" src="https://github.com/user-attachments/assets/526dc47b-70e5-4949-95f9-9ceaa05e4d14" />

### 无版权歌曲收藏

- 采用UnblockNeteaseMusic的重复 ID 方案：向服务端添加歌单时使用 `[歌曲ID, 歌曲ID]`，由服务端真实写入账号歌单，可同步到其他设备。
- 服务端仍拒绝时，提供本地 SQLite 兜底，并在 RN 歌单详情接口响应中注入本地添加的曲目。

### 界面与其它

- 美化、去广告、本地/服务器代理等能力。

<img width="1200" height="2670" alt="75593d8bf217f3315e5507f64ed357da" src="https://github.com/user-attachments/assets/0b4538cc-c4a5-424b-86f0-5bf42e4ea6c1" />

## 已知限制

- 头像挂件、播放器样式、个人主页动效的部分权限/应用流程尚未完整验证。
- 单独点击红心“喜欢”的版权校验尚未完成修复；通过歌单添加流程收藏普通歌单已实测有效。

## 安装

1. 安装 Release 中的 `dolby_beta_1.30-release.apk`。
2. 在 LSPosed 管理器中启用模块 **Dolby**（包名 `com.dolby.dlb`）。
3. 作用域勾选「网易云音乐」。
4. 强行停止并重新打开网易云音乐。

## 构建

环境要求：JDK 17、Android SDK（compileSdk 36）、Gradle Wrapper。

```powershell
$env:JAVA_HOME='D:\dolby-work\tools\jdk17\jdk-17.0.21.1+2'
$env:ANDROID_HOME='D:\dolby-work\tools\android-sdk'
$env:GRADLE_USER_HOME='D:\dolby-work\gradle-home'
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease --no-daemon
```

输出 APK 位于 `app/build/outputs/apk/release/`。

## 说明

本项目仅供学习与个人测试使用。模块通过本地 Hook 修改客户端侧行为；涉及账号数据的写入最终仍由网易服务器决定。
