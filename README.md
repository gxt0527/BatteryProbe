# 电池容量解锁（BatteryProbe）

小米 BAA（Battery Anti-Aging，电池抗老化）策略的一键解除工具。

系统会按电池循环次数分档降低满充截止电压——电池越旧，充得越保守。本工具把电量计里的循环次数改写到第 1 档区间，并把各档的截止电压统一抬到第 1 档水平，让显示容量和充电策略一起回到「新电池」状态。**重启手机即恢复原厂。**

> 需要 Root（KernelSU / Magisk）。会修改系统文件，详见下方[风险与免责](#风险与免责)。

## 下载

安装包通过 [Releases](https://github.com/gxt0527/BatteryProbe/releases) 分发，仓库内不存放二进制。

| 版本 | 安装包 | 大小 | SHA-256 |
|---|---|---|---|
| V1.0.0 | [`BatteryProbe-v1.0.0.apk`](https://github.com/gxt0527/BatteryProbe/releases/download/V1.0.0/BatteryProbe-v1.0.0.apk) | 15.0 MB | `2e8f0bb7030e9550d3a9b41f6148ee96026f7c982292614c066aba765fca95b0` |

已签名 Debug 包，包名 `com.example.batteryprobe`，最低 Android 8.0（API 26）。安装后需在 KernelSU / Magisk 中授予 Root。

| 主界面 | 开启前的免责声明 |
|:--:|:--:|
| ![主界面](docs/screenshots/preview-ui.png) | ![免责声明](docs/screenshots/preview-dialog.png) |

## 功能

- **电池信息**：电量、电压、循环次数、设计容量、满充容量、健康度、温度（广播 + sysfs 双来源，无 Root 时自动降级只显示广播数据）
- **解除锁容**：改循环计数 + 拉平电压档位，一键开关，关闭即回滚
- **原厂备份**：首次开启前自动备份原始循环次数与配置文件，回滚有据可依
- **运行日志**：每一步 su 命令与内核侧证据（`dmesg`）都记录在案，失败时可定位

## 原理

小米的电池策略配置在 `/odm/etc/charger/BAA_config_<device>.json`，格式为：

```
"BAA_ENC:" + base64( iv[16] || AES-128-CBC-PKCS7(json) )
```

密钥固定（逆向自 `libbaa_common.so`），且**没有任何签名校验**——HAL 解密后直接当 JSON 解析。所以可以改值后重新加密回写。解密后的结构大致是：

```
BasedOnCC-VolDown / vendor_id_3 / CN-battery / cyclecount[4]
  每个元素是一档，含 jeita-term-para.{normal,FFC}[].vterm（满充截止电压 mV）
  以及 wire / wireless 的 {normal,FFC}[].step[].mV（CC-CV 分步台阶）
档位由 cyclecount_index_map（min/max/idx）按循环次数映射
```

「解除锁容」一共两步，缺一不可：

1. **改循环计数**：把电量计的循环计数节点写成 60（落在第 1 档区间）。这是 BAA 选档的唯一依据，写完系统里显示的循环次数也会一起变成 60。
2. **拉平电压档位**：把 c1/c2/c3 的 `vterm` 与充电台阶统一抬到 c0 水平（只升不降），再用 `bind mount` 盖到配置路径上，最后 `setprop ctl.stop/start BAA-charger` 让 HAL 重读并下发内核。

几个关键约束（踩过的坑都写进注释了）：

- **必须 `nsenter -t 1 -m`**：只在当前 shell 的 namespace 里 mount，只有自己看得见；HAL 和 `BAA-charger` 在 PID1 的 namespace，必须进同一个才读得到。
- **SELinux 标签要对**：载荷文件的 `chmod/chown/chcon` 必须与目标文件完全一致，否则 HAL 静默读不到（不报错）。
- **回滚不需要改分区**：配置分区是只读的（erofs + dm-verity），`umount` 即回到原厂；循环计数原值备份在 `/data/local/tmp/baa_cycle_orig`。
- **温度窗口一个字不动**：只改电压曲线，不改 `temp-min/temp-max`、不碰驱动。

## 环境要求

| 项 | 要求 |
|---|---|
| 系统 | MIUI / HyperOS，且带 BAA 策略（`/odm/etc/charger/BAA_config_*.json` 存在） |
| Root | KernelSU 或 Magisk，`uid=0` 且能读 `/data/adb` |
| Android | 8.0+（minSdk 26） |
| 已验证机型 | 小米 17 Pro Max（`popsicle`），4 档策略 |

其他机型理论上通用（配置格式与密钥全机型一致），但档位数、路径可能不同，代码里已做多目录扫描与结构递归遍历去适配。

## 使用

1. 安装 APK，在 KernelSU / Magisk 中授权本应用
2. 打开应用，等「Root 已解锁」变绿（无 Root 时点该处可发起授权）
3. 展开解锁卡可看到当前档位、循环次数、原厂截止电压与解锁后的对比
4. 打开开关 → 阅读免责声明 → 确认；关闭开关即回滚

## 构建

环境：JDK 17、Android SDK 35、AGP 8.5.2、Kotlin 2.3.20。首次构建需联网拉依赖。

## 目录结构

```
app/src/main/java/com/example/batteryprobe/
├── MainActivity.kt            # 入口，edge-to-edge + 固定深色
├── MainViewModel.kt           # 状态与开关动作（全程 IO 线程）
├── model/Models.kt            # 电池快照 / 解锁状态 / 操作结果
├── data/
│   ├── BatteryRepository.kt   # 广播 + sysfs 双层读数
│   ├── BaaCodec.kt            # BAA 载荷加解密、档位遍历、电压拉平
│   └── BaaUnlocker.kt         # 部署器：备份 → 改计数 → 挂载 → 重启服务
├── root/RootShell.kt          # su 通道（超时、并发消费输出、分块写文件）
└── ui/                        # Compose 界面与配色
```

## 风险与免责

> **开启解锁电池锁容会修改系统文件，有使设备变砖的风险，本软件不承担任何责任。**

再补充三点实话：

- 抬高截止电压会让电芯充得更满，**老化会略快**，这是化学层面无法避免的代价。
- 修改循环计数后，系统里的循环次数不再反映真实使用情况，二手交易时请如实告知。
- 只在你自己拥有、且能自己承担后果的设备上使用。生产机、唯一主力机请谨慎。

## 许可证

[MIT](LICENSE)
