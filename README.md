# 宝骏云朵 行人警示自动关闭（PedestrianWarningOff）

宝骏云朵（EQ100）车机的一个小工具：每次车机开机或从休眠中唤醒后，**自动关闭行人警示（低速行人提示音）**。

移植自 [Echan1208/SGMW-Starlight_WuLingXingGuang](https://github.com/Echan1208/SGMW-Starlight_WuLingXingGuang)（2025 款五菱星光版，MIT 许可）。守护逻辑、唤醒判断、通知和权限申请与原版一致，**只把“怎么读写行人警示开关”换成了宝骏云朵车机自己的实现**。

> ⚠️ **本项目仅供测试和临时应急使用，不是维修方案。** 行人警示是保护行人安全的功能，蜂鸣器故障请尽快到 4S 店检修，修好后请卸回调 App。使用前请阅读文末免责声明。

## 与星光版的区别（为什么不能直接用星光版）

星光的车机设置应用 `com.sgmw.vehiclesettings` 导出了一个 AIDL 服务 `IVechicleSettingsInterface`，星光版通过绑定这个服务调用 `getPedestrianWarning()` / `setPedestrianWarning(2)`。

宝骏云朵（EQ100，实测提取自 LingOS 4.8.2 的 `SGMWSetting.apk`，版本号 `SGMW-EQ100_SGMWSetting_27a7f88_231118_T`，包名 `com.sgmw.lingos.setting`）**没有这个 AIDL**，它的“车辆设置 → 驾驶 → 行人警示”页面直接通过 `android.car.hardware.property.CarPropertyManager` 读写一个厂商属性：

| 项目 | 云朵（EQ100） | 2025 款星光（原版） |
|---|---|---|
| 设置应用包名 | `com.sgmw.lingos.setting` | `com.sgmw.vehiclesettings` |
| 控制方式 | `CarPropertyManager` 属性 `0x21705074` | AIDL `IVechicleSettingsInterface` |
| 写入值 | `byte[]`：`{1}` = 开，`{2}` = 关 | int：`1` = 开，`2` = 关 |
| 读取值 | `byte[]` 第 1 字节：`0` = 关，`1` = 开 | `0` = 关，`1` = 开 |

云朵设置应用里的对应代码（反编译自 `SGMWSetting.apk` 的 `com.sgmw.lingos.vehiclesetting.manager.PropertyManager`）：

- 读：`getProperty(byte[].class, 0x21705074, 0)`，取返回值 `byte[0]`，`0` 为关、`1` 为开；
- 写：`setProperty(byte[].class, 0x21705074, 0, new byte[]{1})` 打开，`new byte[]{2}` 关闭。

本 App 用反射调用 `android.car` 的 `Car` / `CarPropertyManager` 完成读写，不包含任何私有库。

## 适用范围

| 项目 | 说明 |
|---|---|
| 适用车型 | **宝骏云朵（EQ100）**，LingOS 4.8.2 设置应用（`SGMW-EQ100_SGMWSetting_27a7f88_231118_T`）逆向结果 |
| 其他宝骏 / 五菱车型 | ❌ 不要用，不同车型实现不同（五菱星光请用原版仓库） |
| 实测情况 | ✅ v1.1 已在宝骏云朵 460MAX 灵犀版实车上验证：普通 ADB 安装即可使用，开机/唤醒后自动关闭行人警示生效；诊断界面和日志正常。说明车机上该属性允许普通应用读写。不同配置或 OTA 后可能变化，若失效请先看诊断界面里的“诊断”一栏和日志 |

## 权限说明（重要，请先看）

云朵把行人警示放在 `CarPropertyManager` 的厂商扩展属性里。云朵系统设置应用自己声明了这两个权限：

- `android.car.permission.CAR_VENDOR_EXTENSION`
- `android.car.permission.CAR_INFO`

它们都是系统级（signature|privileged）权限。因此：

- **普通方式安装（甲壳虫 / `adb install`）**：在宝骏云朵 460MAX 灵犀版（v1.1 实测）上可以正常读写，不需要系统权限。若你的车机报 `SecurityException`，说明该固件限制了普通应用，可以看 `adb logcat -s PwOff`，再考虑把 APK 作为系统应用（`/system/priv-app`）安装并加入权限白名单，见下文“以系统应用方式安装（可选，有风险）”。

### v1.1 兼容性说明

车机上 `android.car.Car` 的 `createCar(...)` 方法在不同固件里签名不同。v1.0 写死了两个签名，在云朵实车上报 `NoSuchMethodException`。v1.1 改为列出所有 `createCar` 静态方法，按参数类型自动填参后逐个尝试，并兼容 `CarServiceLifecycleListener` 写法；获取 `CarPropertyManager` 也支持两种 `getCarManager` 重载。

## 功能特点

- **自动关闭**：车机开机、熄火休眠后再唤醒时，自动检测并关闭行人警示
- **尊重手动操作**：只在启动后的一小段时间内起作用，行车途中你手动打开行人警示，App 不会再关它
- **不改系统文件**（普通安装时）：不 Root，不修改系统分区
- **轻量**：安装包约 21 KB，不联网，不收集数据，没有第三方依赖
- **带诊断界面**：打开 App 会显示当前行人警示状态、守护状态、最近一次错误，以及车机 Android 版本、`Car.createCar` 可用签名等诊断信息

## 工作原理

```
车机开机 / 休眠唤醒 / 长时间熄屏后亮屏
 │
 ▼
 进入“守护”状态，每 2 秒查一次行人警示状态（CarPropertyManager 属性 0x21705074）
 │
 ├─ 检测到【开启】→ 发关闭指令（写入 byte[]{2}）
 │
 ├─ 关闭后稳定保持 60 秒 → 退出守护，之后不再干预
 │
 └─ 唤醒后 20 分钟内一直没检测到开启 → 退出守护
```

- 车机熄火后通常是深度休眠而不是关机，所以 App 除了监听开机广播，还会通过“系统时钟跳变”和“熄屏一段时间后亮屏”这两个信号判断车机是否刚被唤醒。

## 安装

### 准备

- 宝骏云朵车机，打开 WiFi ADB（方法因车机版本而异，公开教程：设置 → 系统 → 系统信息连点 10 次 / 系统升级页四角连点进入工程模式，打开 WIFI ADB，端口通常是 `5557`）
- 一台电脑装好 Android Platform Tools（`adb`），或一部装了“甲壳虫 ADB 助手”的安卓手机

### 步骤（普通安装）

```
# 1. 连接车机（IP 和端口按实际替换）
adb connect <车机IP>:5557

# 2. 安装 App
adb install -r YunduoPedestrianWarningOff.apk

# 3. 首次启动一次（激活开机自启，同时能看到诊断界面）
adb shell am start -n com.baojuncloud.pwoff/.MainActivity
```

也可以用甲壳虫 ADB 助手直接选 APK 安装，然后在车机桌面点开“行人警示自动关闭”。

打开后车机上会弹出“行人警示自动关闭：已启动”，并显示诊断界面：

- 当前状态：开启 / 关闭 / 读取失败
- 守护：运行中 / 待机
- 最近错误：没有权限时会显示 `SecurityException` 之类的信息

### 验证是否生效

```
adb logcat -s PwOff
```

正常情况下能看到类似日志：

```
I PwOff : armed: resumed after 3600s sleep
I PwOff : CarPropertyManager ready: android.car.hardware.property.CarPropertyManager
I PwOff : pedestrian warning is ON, sending OFF (attempt 1)
I PwOff : setPedestrianWarning(OFF) sent
I PwOff : pedestrian warning is OFF
I PwOff : disarmed: stayed off for 60s
```

如果看到 `SecurityException` / `Permission Denial`，说明普通安装没有权限，请看下一节。

## 以系统应用方式安装（可选，有风险）

只有在“普通安装被 `SecurityException` 拒绝”且你愿意承担风险时才考虑。方法参考 [shilapi/YunduoApkModify](https://github.com/shilapi/YunduoApkModify) 中云朵 EQ100 的 root + 挂载 `/system` 可写做法（该仓库说明可 `adb root` 后 `mount -o rw,remount /`），**本项目未在实车验证，可能影响车机 OTA 或保修，操作前请自行评估、备份**。

大体步骤（需要 `adb root` 可用）：

1. 把 `YunduoPedestrianWarningOff.apk` 推到 `/system/priv-app/YunduoPedestrianWarningOff/`，权限 644；
2. 把 `privapp-permissions-com.baojuncloud.pwoff.xml` 放到 `/system/etc/permissions/`，权限 644（Android 9+ 特权权限白名单，不放可能拿不到权限或开机报错）；
3. 重启车机；
4. 用 `adb logcat -s PwOff` 或 App 诊断界面确认是否拿到权限。

（如果 remount 失败或动态分区只读，不要强行操作，恢复原状。）

## 卸载

```
adb uninstall com.baojuncloud.pwoff
```

卸载后，行人警示会恢复为车辆原厂的默认行为（每次上电默认开启）。

## 自行编译

项目不用 Gradle，只依赖 JDK 17 + Android SDK 命令行工具：

- JDK 17
- Android SDK Build-Tools 34.0.0
- Android SDK Platform 33（`android.jar`，只用于编译，App 的 minSdk 是 28，兼容 Android 9 及以上；云朵设置应用 targetSdk 为 31，对应 Android 12）

macOS / Linux：

```
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
export ANDROID_HOME=$HOME/Library/Android/sdk
./build.sh
```

Windows PowerShell：

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-17"
$env:ANDROID_HOME = "C:\path\to\android-sdk"
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

第一次编译会自动生成签名文件 `release.keystore`（别名 `pwoff`，密码 `pwoffpass`）。**以后升级必须用同一个签名文件**，否则要先卸载旧版才能安装新版。编译产物 `YunduoPedestrianWarningOff.apk` 在项目根目录，已被 `.gitignore` 忽略，不随仓库提交。

## 项目结构

```
├── AndroidManifest.xml
├── build.sh                      # macOS/Linux 编译脚本：javac → d8 → aapt2 → zipalign → apksigner
├── build.ps1                     # Windows 编译脚本（流程相同）
├── privapp-permissions-com.baojuncloud.pwoff.xml   # 可选：priv-app 安装时的权限白名单
└── src/com/baojuncloud/pwoff/
    ├── VehicleProperty.java      # 云朵行人警示属性 0x21705074 的反射读写封装
    ├── GuardService.java         # 核心逻辑：前台服务，检测并关闭行人警示
    ├── BootReceiver.java         # 开机自启
    └── MainActivity.java         # 启动入口 + 状态诊断界面
```

## 免责声明

**安装或使用本 App 之前，请仔细阅读以下条款。安装或使用即表示你已阅读、理解并同意全部内容。**

1. **仅供测试和应急**：本项目只用于技术研究、测试，以及蜂鸣器故障期间的临时应急，**不是**车辆维修方案，也不能代替任何正规检修。
2. **请及时维修**：行人警示（低速行人提示音）用于在车辆低速行驶时提醒周围行人，是重要的安全功能。蜂鸣器发生故障后，请**尽快到上汽通用五菱 / 宝骏授权 4S 店检修或更换对应部件**，修好后请立即卸载本 App。
3. **安全风险**：关闭行人警示后，车辆低速行驶时行人可能察觉不到车辆靠近。使用期间请**格外注意低速行驶时的行人安全**，尤其在小区、停车场、学校周边等行人密集区域。
4. **适配范围**：本项目对宝骏云朵的适配基于对车机设置 APK（SGMW-EQ100，LingOS 4.8.2）的反编译结果，并在宝骏云朵 460MAX 灵犀版、v1.1 上实测可用；其他年款、配置或车机 OTA 后可能失效。
5. **不承担责任**：本项目按“现状”提供，不作任何明示或暗示的保证。车机安装本 App（包括自行以系统应用方式安装）后出现的**任何故障、数据丢失、功能异常、交通事故、人身伤害、财产损失、车机无法开机或 OTA 失败**，以及由此引起的保修纠纷、法律责任，均由使用者自行承担，作者及贡献者不承担任何责任。
6. **法规风险**：部分国家或地区可能对电动汽车低速提示音有强制要求。使用者应自行了解并遵守当地法律法规，因使用本 App 违反相关规定产生的后果由使用者自行承担。
7. **保修风险**：开启车机调试模式、安装第三方应用、修改系统分区，可能影响车辆或车机的官方保修。请自行评估风险。
8. **非官方项目**：本项目是个人开源项目，与上汽通用五菱汽车股份有限公司、宝骏汽车及相关公司**没有任何关联**，也未获得其授权或认可。文中提到的品牌和车型名称仅用于说明适用范围，其商标归各自权利人所有。

## 许可证

MIT License（沿用上游 [Echan1208/SGMW-Starlight_WuLingXingGuang](https://github.com/Echan1208/SGMW-Starlight_WuLingXingGuang) 的 LICENSE）。
