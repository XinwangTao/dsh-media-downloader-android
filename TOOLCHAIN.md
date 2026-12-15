# Android 工具链（t3 交付）

> 目标：把这台机器从「没有 Android 构建链」带到「hello-world APK 能构建、能装、能启动、能截图存证」。
> 业务代码不在本任务范围内（留给 t4 / t8）。
>
> 结论：**通**。`assembleDebug` 成功，`adb install -r` 成功，`am start` 后前台 Activity 命中本 App，截图落 `verification/toolchain-hello.png`。

---

## 1. 版本矩阵（实测）

| 组件 | 版本 | 位置 |
| --- | --- | --- |
| JDK | OpenJDK 21.0.2 (Oracle) | `<jdk>` |
| Android SDK root | — | `<sdk>` |
| cmdline-tools | 19.0 (build 13114758) | `<sdk>/cmdline-tools/latest` |
| platform-tools (adb) | 37.0.3-16887417 | `<sdk>/platform-tools/adb.exe` |
| platforms | `android-36` (rev 2) | `<sdk>/platforms/android-36` |
| build-tools | `36.0.0`（另有 AGP 自动拉取的 `35.0.0`，未使用） | `<sdk>/build-tools/36.0.0` |
| Gradle | 8.14.3（wrapper） | `<sdk>/gradle-8.14.3` + wrapper 缓存 |
| AGP | 8.13.0 | `android-app/build.gradle.kts` |
| Kotlin (KGP) | 2.1.21 | 同上 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 26 | `android-app/app/build.gradle.kts` |
| AndroidX | core-ktx 1.17.0 · appcompat 1.7.1 · material 1.13.0 | 同上 |

`gradlew.bat` 的 `distributionUrl` 按要求指向 `https://services.gradle.org/distributions/gradle-8.14.3-bin.zip`；
本机已把该发行版预置进 wrapper 缓存（见 §5 坑 2），所以 `gradlew` 不会去慢速官方源下载 137 MB。

---

## 2. App 标识（t4 / t8 请以此为准）

```
applicationId  = com.shortvideo.downloader
namespace      = com.shortvideo.downloader
MainActivity   = com.shortvideo.downloader/.MainActivity
versionCode    = 1
versionName    = 0.1.0-toolchain
APK            = android-app/app/build/outputs/apk/debug/app-debug.apk
```

`aapt2 dump badging` 实测：

```
package: name='com.shortvideo.downloader' versionCode='1' versionName='0.1.0-toolchain' platformBuildVersionName='16' platformBuildVersionCode='36' compileSdkVersion='36' compileSdkVersionCodename='16'
minSdkVersion:'26'
targetSdkVersion:'36'
application-label:'ShortVideo Downloader'
```

启动：

```
adb -s <serial> shell am start -n com.shortvideo.downloader/.MainActivity
```

设备侧复核（2026-12-09 实测）：

```
$ adb shell pm list packages | grep shortvideo
package:com.shortvideo.downloader

$ adb shell dumpsys package com.shortvideo.downloader | grep -E 'versionName|versionCode'
    versionCode=1 minSdk=26 targetSdk=36
    versionName=0.1.0-toolchain
```

---

## 3. 怎么取设备序列号（**不要硬编码**）

无线调试的 adb 端口每次重连都会变：任务书里写的 `<phone-lan-ip>:39735` 在本机已经死了（`cannot connect ... 10061`），
当前实际端口是 mDNS 广播出来的另一个端口（本次为 `40113`）。稳定的是 **mDNS 名**：

```
adb-afa99023-q6q7Cb._adb-tls-connect._tcp
```

统一入口：

```powershell
$serial = .\tools\android\device.ps1        # 输出一个可用序列号（mDNS 名优先）
& "<sdk>/platform-tools/adb.exe" -s $serial shell echo ok
```

实测输出：

```
[device] adb-afa99023-q6q7Cb._adb-tls-connect._tcp (adb in use: <sdk>/platform-tools/adb.exe)
ok
```

（2026-12-09 复核命令：`& "<sdk>/platform-tools/adb.exe" -s (& .\tools\android\device.ps1) shell echo ok` → `ok`）

解析顺序（`tools/android/device.ps1`）：在线 mDNS 名 → 上次缓存序列号 → `adb mdns services` 发现并 connect → `ip:port` 直连兜底。
全都失败时**非 0 退出**并打印可操作提示（不会静默返回空串）。`-Adb <path>` 可覆盖 adb 路径，`-Port <p>` 可直连已知端口。

> ⚠️ 注意写法：`& (.\tools\android\device.ps1) shell echo ok` 在 PowerShell 里不成立 ——
> `&` 会把脚本输出的字符串当作**命令名**去执行（会报「术语 'adb-...' 不会被识别」）。
> 正确写法就是上面那样：`& $adb -s (& .\tools\android\device.ps1) shell echo ok`。
> 想要更省事的写法，dot-source 一个 wrapper：
>
> ```powershell
> . .\tools\android\adb.ps1     # 之后直接 `adb shell echo ok` / `adb install -r <apk>`
> ```

`toolchain` 脚本一律通过 `device.ps1` 取序列号，因此端口再变也不需要改脚本。

---

## 4. 构建 / 安装 / 验证（可直接复跑）

```powershell
# 0) 环境（每个新会话都要，PowerShell 不继承）
. .\tools\android\env.ps1        # 设置 JAVA_HOME / ANDROID_HOME / PATH

# 1) 构建
cd .\android-app
.\gradlew.bat :app:assembleDebug

# 2) 安装 + 启动 + 前台校验 + 截图（一条命令，内部自己解析设备）
cd ..
.\tools\android\install-and-launch.ps1 -Screenshot .\verification\toolchain-hello.png
```

首次（空缓存、从零拉 AGP/Kotlin/AndroidX）：`BUILD SUCCESSFUL in 2m 44s`，`38 actionable tasks: 38 executed`。
`.\gradlew.bat clean :app:assembleDebug`：`BUILD SUCCESSFUL in 9s`（构建缓存命中）。

实测输出（2026-12-09 12:41）：

```
device = adb-afa99023-q6q7Cb._adb-tls-connect._tcp

## install
Performing Streamed Install
Success

## launch
Starting: Intent { cmp=com.shortvideo.downloader/.MainActivity }

## resumed/focused activity
topResumedActivity=ActivityRecord{8072554 u0 com.shortvideo.downloader/.MainActivity t11520}
  ResumedActivity: ActivityRecord{8072554 u0 com.shortvideo.downloader/.MainActivity t11520}
mCurrentFocus=Window{f8350e9 u0 com.shortvideo.downloader/com.shortvideo.downloader.MainActivity}

## screencap -> .\verification\toolchain-hello.png
70810 bytes  C:\...\verification\toolchain-hello.png
magic = 89 50 4e 47 (expect 89 50 4e 47)

OK
```

APK：`android-app/app/build/outputs/apk/debug/app-debug.apk`，**6,377,580 bytes**（`gradlew clean :app:assembleDebug` 后重新生成，尺寸一致）。

截图内容为 App 自身界面（`Toolchain OK / versionName=0.1.0-toolchain / SDK_INT=37 / ABI=arm64-v8a`），
不是桌面、不是通知栏——可作为「APK 真的跑起来了」的存证。

设备侧事实（`getprop` / `wm`）：

```
ro.build.version.release = 17      ro.build.version.sdk = 37
ro.product.cpu.abi       = arm64-v8a
wm size = 1080x2376   density = 640 (override 480)
model = PKJ110
```

`pm list packages | grep shortvideo`：

```
package:com.shortvideo.downloader
```

---

## 5. 坑（都是实测踩到的，按严重度排序）

### 坑 1 · Maven Central 只有 ~40 KB/s，第一次构建会卡十几分钟
`repo.maven.apache.org` 可达但实测 **0.04 MB/s**（拉 `kotlin-compiler-embeddable` 5 MB 用了 123 s），
Gradle 会看起来「卡住在 Starting a Gradle Daemon」。阿里云镜像实测 **8.45 MB/s**，腾讯 **5.51 MB/s**。
处理：`settings.gradle.kts` 的 `pluginManagement` / `dependencyResolutionManagement` 里把阿里云镜像排在 `mavenCentral()` 前面
（`google()` 保持第一，`dl.google.com` 本机 2.45 MB/s 够用）。**坐标不变，只是换传输。**

### 坑 2 · services.gradle.org 只有 ~35 KB/s
137 MB 的 Gradle 发行版要下 ~1 小时。处理：`tools/android/bootstrap-sdk.ps1` 从腾讯镜像下，再用官方 `.sha256` 校验
（实测 `bd711022...f3531` 一致），解压到 `<sdk>/gradle-8.14.3`，并**预置 wrapper 缓存**：

```
%USERPROFILE%\.gradle\wrapper\dists\gradle-8.14.3-bin\cv11ve7ro1n3o1j4so8xd9n66\
```

目录名是 Gradle 对 `distributionUrl` 做 `md5 → base36` 的哈希；里面有解压好的 `gradle-8.14.3`、
原始 zip 和 `gradle-8.14.3-bin.zip.ok` 标记。少了这个目录，`gradlew` 就会去慢慢下载。

### 坑 3 · 无线调试端口会漂
见 §3。旧端口 `39735` 已拒绝连接；`adb devices` 里同时出现 `ip:port` 和 mDNS 名（同一台机器的两个 transport）。
一律走 `tools/android/device.ps1`。

### 坑 4 · AirtestIDE 自带的 adb 34.0.5 不支持 mDNS
用它跑 `adb mdns check` 会报 `ERROR: mdns daemon unavailable`，于是发现不了端口。
处理：默认用 SDK 的 `platform-tools\adb.exe`（37.0.3）。`device.ps1` 里两个路径都探测，SDK 优先。

### 坑 5 · Android 17 的 dumpsys 没有 `mResumedActivity` 了
任务书里的 `dumpsys activity activities | findstr mResumedActivity` 在这台 SDK 37 的设备上**永远为空**。
现在的字段是 `topResumedActivity=` / `ResumedActivity:`（另可用 `dumpsys window | grep mCurrentFocus`）。
`tools/android/install-and-launch.ps1` 对三种写法都匹配，任一命中即通过。

### 坑 6 · `adb exec-out screencap -p > file` 在 PowerShell 里会写出坏 PNG
PowerShell 的重定向会按文本处理字节流（CRLF/编码），产出的 PNG 打不开。
必须用 `cmd /c "adb ... exec-out screencap -p > file"`；脚本里已这么做，并校验 PNG 魔数 `89 50 4e 47`。

### 坑 7 · AGP 8.13 默认 build-tools 是 35.0.0
不显式指定的话，AGP 会自己去下 `build-tools;35.0.0`（本机第一次构建就发生过）。
处理：`app/build.gradle.kts` 里显式 `buildToolsVersion = "36.0.0"`。

### 坑 8 · 机器上没有全局 gradle，且 JAVA_HOME 未设置
所有命令都要么先 `. .\tools\android\env.ps1`，要么在命令里临时设 `JAVA_HOME`。
`local.properties` 里的 `sdk.dir` 已指向 `<sdk>`（Properties 里 `:` 需转义成 `\:`）。

### 坑 9 · 截图可能拍到通知栏 / 横屏
设备被其他操作拉下通知栏或改成横屏时，screencap 拍到的不是 App。
拍之前先 `adb shell cmd statusbar collapse`，并确认 `settings put system user_rotation 0`。
`verification/toolchain-hello.png` 是确认过内容的竖屏整屏图。

### 坑 10 · 首次 `adb install` 偶尔长时间不返回
同一台机同时存在 `ip:port` 和 mDNS 两个 transport 时出现过一次挂起（数分钟无输出）。
`install-and-launch.ps1` 给 install 加了超时（默认 300 s）+ 断开重连 + 重试一次。

---

## 6. 从零重建（换机器时）

```powershell
pwsh -File .\tools\android\bootstrap-sdk.ps1
```

它会：下 cmdline-tools → 接受 licenses → `sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"`
→ 从镜像下 Gradle 8.14.3 并用官方 sha256 校验 → 解压 → 预置 wrapper 缓存。已存在的步骤自动跳过。

---

## 7. 骨架说明（给 t4 / t8）

```
android-app/
  settings.gradle.kts      仓库顺序（google → aliyun → mavenCentral）+ include(":app")
  build.gradle.kts         AGP 8.13.0 / Kotlin 2.1.21（apply false）
  gradle.properties        AndroidX、jvmargs、caching
  gradle/wrapper/          Gradle 8.14.3 wrapper（jar + properties）
  gradlew / gradlew.bat
  local.properties         sdk.dir（机器本地，已 gitignore）
  app/build.gradle.kts     compileSdk 36 / targetSdk 36 / minSdk 26 / viewBinding=true / buildTools 36.0.0
  app/src/main/AndroidManifest.xml   只有 MainActivity（LAUNCHER）
  app/src/main/java/com/shortvideo/downloader/MainActivity.kt   最小 Activity，悬浮显示版本号/API/ABI
  app/src/main/res/layout/activity_main.xml, values/strings.xml, values/themes.xml
```

刻意保持最小：**没有** Compose、没有权限、没有网络代码、没有业务 UI —— 这些是 t4 的活。
t4 若要换 Compose，需要加 `org.jetbrains.kotlin.plugin.compose`（Kotlin 2.x 的 Compose 编译器跟着 KGP 走）并改 `buildFeatures`。

已知边界：本任务只在 debug 变体上验证；release 签名/混淆属于 t8。
