# 电池容量解锁（BatteryProbe）

小米 BAA（Battery Anti-Aging，电池抗老化）策略的一键解除工具。

系统会按电池循环次数分档降低满充截止电压——电池越旧，充得越保守。本工具把电量计里的循环次数改写到第 1 档区间，让显示容量和充电策略一起回到「新电池」状态。**只改电量计计数，配置文件一个字不动。**

> 需要 Root（KernelSU / Magisk）。会改写电量计的循环次数记录，详见下方[风险与免责](#风险与免责)。

## 下载

安装包通过 [Releases](https://github.com/gxt0527/BatteryProbe/releases) 分发，仓库内不存放二进制。

| 版本 | 安装包 | 大小 | SHA-256 |
|---|---|---|---|
| v1.0.1 | [`BatteryProbe-1.0.1-debug.apk`](https://github.com/gxt0527/BatteryProbe/releases/download/v1.0.1/BatteryProbe-1.0.1-debug.apk) | 15.0 MB | `49f03c153f25e6336176bedc0a707930a34b1cf20afab75595f7be9da15e3054` |
| v1.0.0 | [`BatteryProbe-1.0.0-debug.apk`](https://github.com/gxt0527/BatteryProbe/releases/download/v1.0.0/BatteryProbe-1.0.0-debug.apk) | 15.0 MB | `2e8f0bb7030e9550d3a9b41f6148ee96026f7c982292614c066aba765fca95b0` |

已签名 Debug 包，包名 `com.example.batteryprobe`，最低 Android 8.0（API 26）。安装后需在 KernelSU / Magisk 中授予 Root。

| 主界面 | 开启前的免责声明 |
|:--:|:--:|
| ![主界面](docs/screenshots/preview-ui.png) | ![免责声明](docs/screenshots/preview-dialog.png) |

## 功能

- **电池信息**：电量、电压、循环次数、设计容量、满充容量、健康度、温度（广播 + sysfs 双来源，无 Root 时自动降级只显示广播数据）
- **解除锁容**：把电量计循环计数改到第 1 档，一键开关，关闭即写回原值
- **原值备份**：首次开启前自动备份原始循环次数，回滚有据可依
- **运行日志**：每一步 su 命令与内核侧证据（`dmesg` 里的 `smart_charge_file_open` / `cal_checksum`）都记录在案，失败时可定位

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

「解除锁容」= **只改一个数**：

1. **改循环计数**：把电量计的循环计数节点 `/sys/class/xm_power/fg_master/cyclecount` 写成 60（落在第 1 档区间）。这是 BAA 选档的唯一依据，写完系统里显示的循环次数也会一起变成 60，满充截止电压随之回到第 1 档（本机 4535 mV）。
2. **让 BAA 重读策略**：`setprop ctl.start / ctl.restart BAA-charger`，由 HAL 读配置后经 ioctl 把参数下发给内核。

> 内核的 `mca_smart_charge` 只在 HAL 启动时读一遍配置（`dmesg` 里 `smart_charge_file_open` / `cal_checksum` 与 init 的 service start 严格一一对应），所以第 2 步省不掉 —— 只改计数不重跑，内核里还是旧档位的参数表。`BAA-charger` 虽然标了 `oneshot`，实际会长期驻留（实测单次 26s ~ 1808s），因此这里不做 `stop`，按状态直接 `ctl.restart` / `ctl.start`：init 内部的 kill→start 实测只隔约 0.7ms。

### 为什么 v1.0.1 不再改配置文件

v1.0.0 会把 c1/c2/c3 的 `vterm` 与充电台阶抬到 c0 水平、加密后用 `bind mount` 盖到配置路径上，作为「电量计把计数刷回真实值」的双保险。实测发现这条路会踩到内核 bug：

```
OS4.0.10 · 内核 6.12.69 · 两次硬重启现场（/data/vendor/diag/last_kmsg）
Unable to handle kernel NULL pointer dereference at virtual address 0000000000000690
Internal error: Oops: 0000000096000005 [#1]   Comm: vendor.xiaomi.h…
pc : smart_charge_ioctl+0x24/0x1cc [mca_smart_charge]
Code: … f9401008 (f9434913)      ← ldr x8,[x0] ; ldr x19,[x8,#0x690]
→ Kernel panic → msm_watchdog: Causing a QCOM Apps Watchdog bite!
```

`mca_smart_charge` 在 HAL 重启并发 ioctl 时没有判空，一崩就是内核 panic + 看门狗咬死整机重启（两次都发生在「开关解锁」后 1~2 分钟内）。而载荷对电压提升没有任何额外贡献 —— 循环计数改成 60 本身就把档位切到了第 1 档。所以 v1.0.1 直接把「改配置文件」这一层整个删掉：不写 `/odm`、不 `mount`、不 `umount`。

载荷到底有没有用，内核自己给了答案 —— 同一个 `cyclecount` 下，配置的校验和完全一致：

| 配置文件 | cyclecount | 内核 `cal checksum` |
|---|---|---|
| 载荷（各档拉平到 c0） | 60 | **35298** |
| 工厂原文件 | 60 | **35298** |
| 工厂原文件 | 309 | 35844 |

因为载荷只把 c1/c2/c3 抬到 c0 的水平，c0 本身一个字节都没动；档位落在第 1 档时，两份文件对内核完全等价。换句话说：**载荷是纯冗余，只带来了改文件的风险。**

几个仍然成立的实现约束：

- **必须 root**：读 `/odm` 要过 SELinux，写 fg 计数与 `setprop ctl.*` 要 uid=0。
- **回滚只改计数**：循环次数原值备份在 `/data/local/tmp/baa_cycle_orig`，关闭开关写回；配置文件与分区从头到尾没被碰过。
- **温度窗口一个字不动**：只选档，不改 `temp-min/temp-max`、不碰驱动。
- **`nsenter -t 1 -m` 只用于读**：app 的 mount namespace 是 init 的 slave，只有进 PID1 的才看得到 HAL 真正读到的那份配置。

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
│   ├── BaaCodec.kt            # BAA 载荷解密、档位遍历与电压解读（只读）
│   └── BaaUnlocker.kt         # 部署器：备份计数 → 写 60 → 让 BAA 重读策略
├── root/RootShell.kt          # su 通道（超时、并发消费输出、分块写文件）
└── ui/                        # Compose 界面与配色
```

## 风险与免责

> **开启解锁电池锁容会改写电量计的循环次数记录，可能带来未知风险，本软件不承担任何责任。**

再补充三点实话：

- 让电池重新按更高的截止电压充满，**老化会略快**，这是化学层面无法避免的代价。
- 修改循环计数后，系统里的循环次数不再反映真实使用情况，二手交易时请如实告知。
- 只在你自己拥有、且能自己承担后果的设备上使用。生产机、唯一主力机请谨慎。

## 更新日志

### v1.0.1

- **修复**：开启/关闭解锁后 1~2 分钟内死机重启。根因是 OS4.0.10 内核 `mca_smart_charge`
  在 HAL 重启并发 ioctl 时空指针崩溃（`smart_charge_ioctl+0x24`，访问 `0x690`）→
  Kernel panic → `msm_watchdog` 咬死，整机复位。
- **变更**：不再用 `bind mount` 改写 `BAA_config_*.json`，只写电量计循环计数；
  服务重启从 `stop → sleep(700) → start` 改为按状态 `start / ctl.restart`，空窗压到最小。
- **变更**：界面「原厂备份」改为「循环原值」；检测到 v1.0.0 遗留的载荷挂载时会提示并在开/关时自动清理。

### v1.0.0

- 首个版本：改循环计数 + 拉平电压档位（`bind mount` 载荷）。
- **已知问题**：在 OS4.0.10 上开关解锁后可能死机重启，请升级到 v1.0.1。

## 许可证

[MIT](LICENSE)
