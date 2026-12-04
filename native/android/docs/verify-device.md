# 真机验收清单

目标：用一台 Android 手机证明 1.4 的功能真实可用。全部通过后，
README 的「验证状态」才能把手机端一栏划掉。

## 0. 前置

- Mac 上 OneZion Connect 在跑：菜单栏图标存在，且
  `curl -H "X-PhoneClip-Token: $(python3 -c 'import json;print(json.load(open("'"$HOME"'/Library/Application Support/PhoneClip/config.json"))["token"])')" http://127.0.0.1:47411/v1/ping`
  返回 `{"ok":true}`。
- 手机与 Mac 在同一 Tailscale 网络（或同一局域网）。
- Mac 上的 `ffmpeg` / `ffprobe` 可用（`brew install ffmpeg`）。
- macOS 防火墙若开启，允许 `python3` 接收入站连接（转写测试用本机 mock 端点）。

## 1. 让手机可被 adb 看到

任选其一：

- **USB**：开发者选项 → USB 调试 → 插线 → `adb devices` 出现设备。
- **无线调试**（ColorOS：开发者选项 → 无线调试 → 使用配对码配对）：
  `adb pair <ip>:<pair-port>`，再 `adb connect <ip>:<connect-port>`。

确认：

    adb devices            # 状态必须是 device，不能是 unauthorized
    adb shell getprop ro.product.model

## 2. 一次授权（只需一次）

App 会被自动安装并启动。首次可能需要在手机上手动允许：

- 「所有文件访问」：脚本检测不到时会自动跳到设置页，打开开关后重跑
  （ColorOS 拒绝 adb shell 写 appops，这个开关只能手动在设置页授予）。
- 自启动：设置 → 应用 → 自启动 → 允许 OneZion Connect（不开放 adb）。
- 电池：耗电管理 → 允许后台活动。

## 3. 跑验收

    ./selftest.sh <serial>

脚本会：编译并安装当前源码的 APK、授予图片/通知权限、
推入一段 1080p 测试视频与一段音频、起本机 mock 转写端点，然后断言：

| 断言 | 通过标准 |
|---|---|
| 侧车列目录 | `GET /v1/sidecar/probe?path=/sdcard/Download` 结果含 `pc_test.mp4` |
| 侧车下载 | `~/Downloads/PhoneClip/pc_test.m4a` 出现 |
| 手机端转写 + 同步 | 配置的转录文件夹里出现 `*-pc_test.m4a.txt`，内容含 `mock transcript` |
| 720p 压缩 | `~/Downloads/PhoneClip/pc_test-720p.mp4` 宽度 = 1280 |
| AAC 压缩 | `~/Downloads/PhoneClip/pc_test-96k.m4a` 码率 ≤ 120 kbps |

最后应打印 `RESULT: 5 passed, 0 failed`。

## 4. 手工确认（脚本不覆盖）

- 用相机拍一张照片：Mac 应弹提示，剪贴板可直接粘贴该照片。
- 点「发送剪贴板」磁贴：Mac 收到手机当前复制的文字/图片。
- App 内「手机文件…」：能浏览 `/sdcard` 并下载文件。
- 杀掉 App 后重新拍照：前台服务应自动恢复（或从最近任务重新打开）。

## 5. 失败时

- `unauthorized`：在手机上确认 USB 调试授权弹窗。
- 手机连不上 Mac：`adb shell "toybox nc -z -w 2 <mac-ip> 47411"`，返回 0 才算通。
- 转写超时：macOS 防火墙拦截 mock 端点，或 Tailscale 未开。
- 压缩输出缺失：`adb logcat -s PhoneClip` 看 `compresstest` 分支的异常。
- 所有分享/压缩都提示「Mac 同步未启动」：前台服务被系统限制，
  打开 App 再操作；仍失败则看 `adb logcat | grep ForegroundServiceStartNotAllowed`。

## 6. 受控执行（Shizuku）— 2026-11-30 初版；2026-12-02 验收见 §8

一次准备（每次重启后都要重做，除非 Shizuku 显示已运行）：

1. 安装 Shizuku（`/tmp/shizuku-dl/shizuku.apk`，官方 13.6.0，包名 `moe.shizuku.privileged.api`）。
2. 手机开「开发者选项 → 无线调试」，在 Shizuku 里按提示配对并启动服务。
   USB 可用时也可以：`adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh`。
3. 打开 OneZion Connect → 设备 → 受控执行（Shizuku），开关打开，允许 Shizuku 授权弹窗。

验证（手机与 Mac 在同一网络或都在 Tailscale 上即可，不需要 USB）：

| 断言 | 命令 | 通过标准 |
|---|---|---|
| 身份 | `tools/phone.sh exec id` | `uid=2000(shell)` |
| 包列表 | `tools/phone.sh exec pm list packages -3` | 列出第三方包 |
| 白名单拒绝 | `tools/phone.sh exec sh -c "id"` | `refused: not allowed: sh`，手机不执行 |
| 默认关闭 | 关掉开关后同样命令 | `error: remote exec disabled` |
| 限速 | 一分钟内第 31 次 | `error: rate limited` |
| 截图 | `tools/phone.sh exec screencap -p /storage/emulated/0/Download/s.png` | `ok: True`，随后 `GET /v1/sidecar/get?path=…` 能取回 |

失败对照：

- `shizuku not installed` / `not running` / `permission not granted`：Shizuku 服务没起来，
  或授权弹窗没点允许。ColorOS 可能限制后台启动，先在 Shizuku 前台点一次「启动服务」。
- `shizuku bind timed out`：UserService 没能起来，看 `adb logcat -s PhoneClip`。
  常见原因是 ColorOS 的 HansManager 冻结了 Shizuku 管理 App（Shizuku 日志出现
  `server binder not received`）；先把 Shizuku 切到前台再试，绑定成功后 UserService
  会持续存活。开发者选项 →「禁止权限监控」必须打开，否则授权弹窗不出现。
  其余原因包括 `ExecService` 被 R8 改名或进程创建失败。
- `shizuku service unavailable`：binder 已死；重启 App 后再试。

## 7. 文件同步升级 — 2026-12-01（1.4.31，待真机）

准备：Mac 更新到带「分享文件到手机…」的构建；手机装 1.4.31。

| 断言 | 操作 | 通过标准 |
|---|---|---|
| 下载目的地 | 设备 → 连接设置 → 接收文件保存到「下载」；Mac 分享窗口发 3 个文件 | 手机通知「已保存到 下载/ZionConnect（3 个）」；系统文件管理器可见 |
| 文档目的地 | 改「文档」；再发一批 | 文件出现在 Documents/ZionConnect |
| 剪贴板目的地 | 改回「剪贴板」；发送后长按输入框粘贴 | 多文件以多项 ClipData 粘贴 |
| 多家多文件 | Mac 分享窗口一次拖入 5 个不同大小文件 | 全部送达，无遗漏；>200 MB 的单文件被跳过且有提示 |
| 流式 | 发送一个 100 MB 以上文件 | 手机内存无明显尖峰；下载完成后文件完整（sha1 与 Mac 源一致） |
| 无重试 | 发送过程中杀 Mac 服务再恢复 | 不会出现重复文件（命令 0 重试，手动重发即可） |

## 8. 远程控制验收 — 2026-12-02

验收设备：OnePlus Ace 3 Pro (PJX110)，2026-12-02。

准备：

- Mac 已 `./install-mac.sh`（守护进程含定向投递与 presence）。
- 手机装 1.4.31+，Shizuku 已启动，设备 → 受控执行（Shizuku）已打开。
- 不需要 USB：App 长轮询 Mac，手机只要能上网即可。

| 断言 | 命令 | 通过标准 |
|---|---|---|
| 身份 | `tools/phone.sh exec id` | 输出含 `uid=2000(shell)`（Shizuku 的 shell 身份） |
| 包列表 | `tools/phone.sh exec pm list packages -3` | `ok: True`，列出第三方包 |
| 按键 | `tools/phone.sh exec input keyevent 224` | `ok: True  code: 0`（224 = 唤醒屏幕） |
| 点击 | `tools/phone.sh exec input tap 500 1200` | `ok: True` |
| 滑动 | `tools/phone.sh exec input swipe 500 1500 500 500 300` | `ok: True` |
| 启动界面 | `tools/phone.sh exec am start -n <包名>/.<Activity>` | `ok: True`，该 Activity 到前台 |
| 截图 | `tools/phone.sh exec screencap -p /storage/emulated/0/Download/pc_test.png` | `ok: True`；随后 `tools/phone.sh raw "/v1/sidecar/get?path=/storage/emulated/0/Download/pc_test.png"` 返回 `ok:true`，文件落到 `~/Downloads/PhoneClip/` |
| 拒绝自由文本 | `tools/phone.sh exec input text hi` | `error: refused: only input keyevent, tap or swipe`，手机不执行 |
| 拒绝 shell | `tools/phone.sh exec sh -c "id"` | `error: refused: not allowed: sh` |
| 默认关闭 | 关掉「受控执行」后再跑 | `error: remote exec disabled` |
| 限速 | 一分钟内第 31 次 | `error: rate limited` |

多设备与在场：

| 断言 | 命令 | 通过标准 |
|---|---|---|
| 指定设备 | `tools/phone.sh exec --dev phone-0a1b2c3d id` | 只有该设备执行；另一台在线手机不响应 |
| 默认目标 | 两台都在线时 `tools/phone.sh exec id` | 发给注册表里最新的在线手机 |
| presence | `tools/phone.sh presence` | `presence: busy\|idle (since YYYY-MM-DD HH:MM:SS)` |
| 等待空闲 | `tools/phone.sh presence --wait 60` | 已空闲立即返回；busy 最多等 60 s，超时在 stderr 提示 |
| exec 忙提示 | owner 正在用手机时 `tools/phone.sh exec id` | stderr 出现 `note: owner is using the phone (busy since …)`，命令仍执行 |

接口与心跳（agent 直接调用时）：

- 心跳 query 携带 `presence=busy|idle&presence_since=<epoch s>`；熄屏/亮屏/解锁事件会立刻补发一次心跳。
- `GET /v1/presence?dev=<id>&wait=<s>` 返回 `{ok, dev, state, since, waited_ms, timed_out}`；
  `wait>0` 且当前为 `busy` 时挂起到该设备变 `idle`（上限 300 s）。
- 探针不写设备注册表：`/v1/presence?dev=` 与 sidecar `?dev=` 请求不带 `devkind`，不算心跳，
  不会把已离线手机「幽灵上线」。

协议测试：`python3 tests/server_test.py` → `RESULT: 57 passed, 0 failed`
（2026-12-02 实测。文件共 58 个 `check()` 调用点：有 javac + android.jar 时执行 57 个，
跳过生产客户端整块时执行 55 个，编译失败分支与成功分支互斥。Task C 定向投递基线为 47/47，
Task E 加入 presence 与探针断言后为本轮数字。）

## 9. ADB 通道矩阵 — 2026-12-02 实测

| 项目 | Ace 3 Pro (PJX110，未 root) | OnePlus Open (CPH2551，已 root) |
|---|---|---|
| 当前 adbd TCP | `service.adb.tcp.port=5555`，监听中（仅本次开机） | `persist.adb.tcp.port=5555`，监听中 |
| 重启后 | 端口丢失，需重新开启（开发者选项的 USB 调试仍是开，但 TCP 端口要重新武装） | 持久属性，重启后仍监听 |
| root | 无；ColorOS 拒绝 adb shell 的 `appops set`/`pm grant` | 有；Magisk `/debug_ramdisk/su`，uid 0 |
| 实测时 WiFi | 192.168.1.20/24（宿舍/大厅路由） | 192.168.1.20/24 |
| 实测时 Mac | 10.128.55.165 (HKU-SH)，不同网段，直连失败 | 同左 |
| 手机上的 VPN | Clash Meta（VLESS → vpn.onezion.top） | 同左 |
| 手机上的 Tailscale | 离线（Android 只允许一个 VPN，Clash 占着） | 离线，已安装 |
| App exec 通道 | 已验证：`id` → uid=2000 shell | 更新到 1.4.31 后可用（Shizuku 状态待验证） |

今天不插线就能用的：

1. **控制通道（任意有互联网的网络）**：App 长轮询 Mac 守护进程，路径为
   Clash → VLESS → sg-proxy → tailnet → Mac。`tools/phone.sh exec …`
   在 Ace 上以 shell 身份运行白名单 argv；2026-12-02 04:05 已验证 `id`、
   `pm list packages -3`、`input keyevent`、`screencap`，`input text` 被正确拒绝。
2. **原始 ADB，仅同一局域网**：adbd 在本次开机监听 5555，Mac 与手机在同一子网时
   可以 `adb connect <手机局域网 IP>:5555`；跨 HKU-SH ↔ 宿舍路由时不行。

随时可用原始 ADB 的路径（均未落地）：

- **Tailscale 作为手机唯一 VPN**（替换 Clash）：任意 tailnet 节点
  `adb connect 100.64.0.10:5555`。要 owner 在每台手机上二选一，和 Clash 冲突。
- **反向 SSH 隧道走 Clash VPN**（rooted Open）：手机 `ssh -R` 到
  sg-proxy，把 adbd 5555 暴露在 tailnet 端口。需要 Termux 或 root sshd
  （尚未安装），与现网 VPN 零冲突。
- **无线调试 + mDNS**（Ace）：配对信息保留，但连接端口每次重启都变，需
  `adb mdns services` 重新发现；HKU-SH 可能屏蔽 mDNS。

诚实边界：

- 目前没有手机在 Clash 为活动 VPN 时拥有可达的 tailnet 地址。
- ColorOS 拒绝 shell `appops set`/`pm grant`；需要特殊访问权限的授权（如全盘文件）
  只能走设置页的 UI 开关，adb 代授会被拒绝。
- Ace 的 adbd 5555 重启即失效，持久化属性需要 root。

## 10. 屏幕时间插件（元数据）— 待真机（2026-12-02）

> 只在不使用手机的安全窗口做。自动内容追踪暂停：整屏截屏无法证明画面属于
> 当前 App，可能包含通知/叠加层/密码/验证码；等待单 App 系统授权模式。
> 未来内容方案见 `docs/research/2026-12-02-android-single-app-capture.md`。

1. **元数据模式**：设备 tab → 健康使用 → 打开「屏幕时间」。
   - 授权「使用情况访问」后，卡片显示今天时长/解锁次数。
   - 时间线页只出现 App 段，没有窗口标题/摘要；撤销授权后提示未授权，不伪造数据。
2. **内容路径**：本版本不注册无障碍服务、不产生帧/OCR；界面不应出现内容开关。
   若未来构建出现内容开关，先不要测试/开启，等独立审查。
3. **暂停**：关闭总开关后不再产生新记录；已有历史仍可查看。
4. **清除**：只有删除完成才刷新并显示「已清除」；失败显示「清除未完成」。
   DB 为空、帧目录为空；不承诺取证级擦除；升级不自动删旧文件。
5. **颜色/布局**：dynamic color、深色模式、大字体下卡片与时间线不重叠；
   日期前后切换不 ANR（读取在后台线程）。
6. **边界**：ColorOS 后台限制下 `UsageStatsManager.queryEvents` 若为空，
   UI 显示「今天还没有数据」，不伪造。
7. **不做**：不启用/验证自动截屏、OCR 或窗口文字；不部署旧 APK；
   不在手机使用时安装。

## 11. FLAG_SECURE 实测 — OnePlus Open (CPH2551, Android 16, 2026-12-02)

合成页面：`SecureProbeActivity`（设置 FLAG_SECURE，只显示 `SECURE-PROBE-1234`）。

| 路径 | 结果 |
|---|---|
| `adb shell screencap`（shell） | 近黑帧；安全层生效 |
| `su -c screencap`（Magisk uid=0） | 同样近黑帧；**root 本身不绕过** |
| `AccessibilityService.takeScreenshot()` | 返回成功但画面近黑，**不是** `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW` |
| 空白帧检测 + 无障碍文字回退 | 丢弃黑帧，读取并保存 `SECURE-PROBE-1234`（83 chars） |
| Quick Settings「屏幕快照」磁贴 | 触发透明 CaptureNowActivity，900 ms 后截屏；回退成功 |

结论：这台机器上要拿到 **像素**，需要 LSPosed「Enable Screenshot」模块（当前未启用）；
否则用无障碍文字回退（只有文字，没有图片）。不要把合成探针的结论外推到银行/密码类 App。
