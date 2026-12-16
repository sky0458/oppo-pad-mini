# OPPO Pad Mini · 远程桌面

在 Android 平板上通过 VNC 操作家里的 Mac。应用支持局域网地址和 Tailscale 跨网连接，默认将远端桌面显示在当前屏幕。接入独立 HDMI 显示器后，可以把同一会话的画面移到外屏，继续用 Pad 控制。应用使用 Android 标准接口，最低支持 Android 8.0（API 26）。

## 在 Pad 上连接 Mac

1. 在 Mac 的「系统设置 → 通用 → 共享 → 屏幕共享」开启共享，并授权要登录的本地用户。终端命令 `id -un` 可以查看当前用户的短用户名。
2. 同一局域网使用「直接地址」。已经通过 WireGuard 或 ZeroTier 互通的设备也可以使用隧道内地址。RFB 画面和输入采用明文传输，请将 TCP 5900 留在可信网络内。
3. 安装固定签名的 `external-vnc-test.apk`。在 VNC 管理页点右下角的 `+`，填写连接方式、主机、端口（默认 5900）和认证方式，再保存。需要时可拖动 `+` 调整位置。
4. 点击连接卡片发起连接。缺少凭据时，按提示补填并重试。连接成功后进入远程画面，右上角的齿轮打开会话控制，键盘图标打开 87 键远端键盘。返回时确认断开即可回到管理页。

| 认证方式 | 适用配置 |
| --- | --- |
| 自动 | 根据填写的凭据和服务端声明的能力选择认证。 |
| Mac 账号密码 | macOS 屏幕共享的本地短用户名和登录密码，使用 Apple DH（类型 30，AES-ECB）。 |
| Mac 账号（CBC 兼容） | 针对使用不同加密格式的服务端测试 Apple DH 登录。 |
| VNC 专用密码 | 在 Mac 单独开启 VNC 密码控制后使用。标准类型 2 认证使用密码的前 8 个字节。 |

主页可以按名称或地址搜索。连接卡片的菜单提供编辑、设为默认和删除。左侧抽屉的「设置」包含传输质量、触控、鼠标、无障碍和诊断选项。

在配置表单开启「在此设备上加密保存密码」可记住密码。编辑有已存密码的连接时，保持开关开启并留空可沿用。关闭开关并保存会清除该连接的已存密码。补填框中的凭据用于当前会话及其自动重连，退出会话后清除。密文与配置 ID 绑定，密钥由 Android Keystore 保管。重装或清除应用数据后需要重新录入。

若看到 `AUTH_REQUIRED`，按界面标出的字段填写。Mac 账号认证使用本地短用户名和 Mac 登录密码，VNC 专用密码使用服务端独立配置的密码。服务端拒绝、认证方式不兼容和网络失败会分别提示。

## Tailscale 跨网连接

1. 在 Pad 和 Mac 上安装并连接 Tailscale，将它们加入同一个 Tailnet。确认 Pad 可访问 Mac 的 TCP 5900，并在 Mac 开启屏幕共享。若启用了应用排除列表，确保本应用走 Tailscale VPN。 [Android 安装](https://tailscale.com/kb/1079/install-android) · [macOS 安装](https://tailscale.com/kb/1016/install-mac)
2. 在「添加连接」中选择「Tailscale」。填写 Mac 的完整 MagicDNS 主机名（如 `studio.example.ts.net`），或填写它的 Tailscale IP。完整主机名可同时返回 IPv6 和 IPv4。 [MagicDNS](https://tailscale.com/kb/1081/magicdns)
3. 点击保存的卡片。应用通过 Pad 的 Tailnet VPN 解析并连接，优先尝试可用的 IPv6 端点。IPv6 快速失败时立即尝试 IPv4，等待 250 毫秒仍未连通时也会启动 IPv4。最快连通的 TCP 连接用于 VNC 登录。

Tailscale 负责加密、NAT 打洞和中继回退。会话控制显示实际使用的 VNC 端点地址族。实测 P2P 时，让 Pad 和 Mac 接入不同网络，在 Tailscale 的设备诊断中 Ping 对端，或在装有 CLI 的 Mac 上运行以下命令，将示例地址换成 Pad 的 Tailscale IP。 [连接类型](https://tailscale.com/kb/1257/connection-types)

```sh
tailscale ping --until-direct 100.101.102.103
tailscale status
```

Ping 显示对端 IP 和端口时已建立直连。输出 `DERP(...)` 或 Peer Relay 时正在使用中继。分别确认直连可用时和只可中继时能登录 Mac、显示画面并操作键鼠。在「应用反馈」切到 DEBUG 可查看拨号方式、选中的端点地址族和拨号耗时。

### 连接 Tailscale 子网中的主机

如果 Mac 位于子网路由器后面，在连接配置中选「Tailscale」，填 Mac 的内网 IP 和屏幕共享端口，默认 5900。子网路由器负责发布网段，管理员批准该路由并允许 Pad 访问目标端口。应用会检查 Android VPN 中到目标 IP 的具体路由，并把连接绑定到同一 VPN。 [Tailscale 子网路由](https://tailscale.com/kb/1019/subnets)

看到 `TAILNET_ROUTE_UNAVAILABLE` 时，检查该网段是否已批准并下发到 Pad。看到 `TAILNET_TCP_FAILED` 时，检查目标 Mac 的屏幕共享、TCP 端口、防火墙和 Tailnet 访问规则。

如果 Pad 通过 FlClash 使用 Mihomo 的 Tailscale 出站，请开启 TUN，将目标网段指向该出站，并把这条规则放在通用局域网直连规则之前。支持此选项的内核可在出站配置中设置 `accept-routes: true`。在本应用选择「直接地址」，由 FlClash 的 VPN 路由接管连接。 [Mihomo Tailscale 出站](https://github.com/MetaCubeX/mihomo/blob/v1.19.34/adapter/outbound/tailscale.go)

## 本地显示与远端显示器

| 操作 | 画面和会话 |
| --- | --- |
| 默认连接 | 「本地显示」为「当前屏幕（Pad）」。连接时无需接入 HDMI。 |
| 插入或切换 HDMI | 插入后继续显示在原屏幕。在「本地显示」选中外屏并点「使用此屏」，待窗口成功打开后，Pad 切为全屏触控板。外屏可显示为独立窗口时才会列出。 |
| 回到 Pad | 选择「当前屏幕（Pad）」并点「使用此屏」，或拔下正在使用的外屏。已有画面、光标位置和远端连接继续使用。 |
| 横竖屏旋转 | 保留会话、本地输出和所选远端屏幕。窗口重建会复用可信画面，必要时请求重新同步。应用进程退出后需重新连接。 |
| 选择 Mac 的屏幕 | Apple 屏幕共享在收到多屏布局后通过 `SetDisplay` 选择「显示器 1」，随后同步该屏幕的完整画面。普通 VNC 在收到可用画面后根据 `ExtendedDesktopSize` 布局裁切。单屏或缺少多屏布局时显示服务端画面，菜单也可选完整桌面、手动区域或左右半幅。 |

「画面」可选适应、裁切铺满和拉伸。适应模式可能留有黑边。「设置 → 画面 → 本地渲染档位」提供「4K 原画质（默认）」与「4K 流畅（按实际显示视口渲染，保留完整 4K 桌面纹理）」。画面、光标和直接触控使用同一套视口坐标，选中远端组合桌面的子区域时也会带上区域偏移。「远端分辨率」需要服务端支持 `SetDesktopSize`，macOS 内置屏幕共享可在 Mac 系统设置中调整分辨率。流畅档可在会话的「显示」中启用远端自动降档。先用分辨率诊断包在同一 Mac、连接端点和显示器上验证降档及恢复，再复制记录并粘贴到正式包。启用仅限当前连接，使用记录中的 1440p 或 1080p 尺寸。停止时会尝试通过当前连接恢复原尺寸。服务端拒绝或连接中断时查看 Mac 的显示设置。

远程页右上角的齿轮默认使用 50% 不透明度。「设置 → 画面 → 右上角按钮不透明度」可设为 20%–100%，下次连接生效。齿轮打开右侧浮动工具，面板覆盖在桌面上方，空闲 5 秒后收起。右侧工具栏上滑选下一块独立显示器，下滑选上一块，首尾循环。Mac 端切屏后，以同步完成的屏幕为起点继续切换。「显示 → 全部显示器」可手动打开合并桌面。

## 触摸、实体键鼠与快捷键

| 输入方式 | 操作 |
| --- | --- |
| 直接触控 | 轻点当前位置单击左键，单指拖动按住左键，长按点击右键，双指上下滑动滚动。黑边上的起点会被忽略。 |
| 触控板（默认） | 单指相对移动或轻点左键，长按后拖动，双指轻点右键或上下滚动。「设置」可指定默认模式，会话控制可切换当次模式。使用外屏时 Pad 自动使用触控板。 |
| Apple 触控板 | 相对指针加速、单指轻点/双击/双击按住拖动、双指轻点右键、双指自然滚动与惯性取消、双指横向滚动。双指缩放（默认关闭，防误触滚动，可选 Command 缩放或 Ctrl 滚轮）与三指滑动（默认切换 Mac 桌面/调度中心/应用窗口，可选前进后退或关闭）均可在设置与会话中配置并实时生效。新接触会清除积压的触控滚动。失焦、切屏或断线时自动停止惯性并释放修饰键与按钮。 |
| 实体鼠标 | 默认尝试 Android Pointer Capture。捕获时使用相对位移。释放或系统拒绝捕获时，在 Pad 桌面按指针位置操作，使用外屏时在 Pad 控制区内相对移动。用手指点齿轮可以释放捕获。 |
| 实体键盘 | 控制区获得焦点后转发字母、功能键、方向键和 Ctrl、Alt、Shift、Meta 等修饰键。可从菜单进入系统无障碍设置，启用本应用的按键过滤。Android、ColorOS 和其他无障碍服务决定哪些组合键会交给应用。 |
| 浮动键盘 | 从悬浮工具的「键盘」打开 ANSI 87 键布局。按住顶部中央的把手可移动键盘，键盘外继续使用当前触摸模式。修饰键点按锁存，输入下一键后释放。 |

打开本地菜单、进入其他窗口、切换输出或断开时，会取消当前手势，并在连接可用时释放远端已按下的键和鼠标按钮。连接配置、密码框和本地弹窗接收本地输入。

在「设置 → 输入」或会话「更多」可分别调整实体鼠标、模拟触控板、物理滚轮和双指滚动速度。新安装的初值为 3×、3×、5×、8×，指针和滚动加速均开启。升级保留现有增益的参考值，可用「恢复输入参数默认值」切换到新初值。会话内调整即时生效。触控板默认采用 Apple 自然滚动，物理滚轮以 Android 的滚轮方向为准。

如果远端画面自带光标，可在「设置 → 输入」把光标大小调到 0%，隐藏本地叠加光标。应用反馈导出同时包含画面性能与关键会话事件，并注明各自的保留时间。

浮动键盘默认不透明度为 70%。在「设置 → 输入」可调整键盘不透明度（20%–100%）和大小（60%–100%），下次进入远程页生效。从 v0.16.1 或更早版本升级时，默认触摸模式会重置为触控板。需要直接触控时可在「设置 → 输入」重新选择。

「设置 → 关于 App」可核对版本、构建时间和 Git 提交。「应用反馈」默认导出本次运行，也可选当前远程会话或全部保留历史。

## 传输质量、编码策略与恢复

「设置 → 传输质量」配置下次连接。会话控制中也能修改模式、帧率上限、编码策略和自动重连。模式、帧率和自动重连实时应用并保存。色彩和编码策略保存后在下次新建会话生效。

| 模式 | 初始 FPS | 自动调档范围 | 下次连接默认色深 |
| --- | ---: | --- | --- |
| 自动适应（新安装默认） | 30 | 5–60，高级上限 90 | RGB565 / 16 bpp |
| 高清 | 60 | 15–60，高级上限 90 | RGB888 / 32 bpp，24 位有效色彩 |
| 均衡 | 20 | 10–30 | RGB565 / 16 bpp |
| 弱网 | 10 | 5–15 | RGB565 / 16 bpp |

固定帧率支持 5、10、15、20、30、60、90 FPS。新安装的两个默认目标均为 30 FPS。升级时，旧版已保存的固定帧率和上限会分别作为呈现与请求的初始设置。保存后可独立调整。色彩可跟随模式，也可手选。自动重连沿用当前会话色彩。

### 编码策略与实际观测

「设置 → 传输质量 → 编码策略」和会话控制中可选择以下策略：

| 编码策略 | 说明与默认行为 |
| --- | --- |
| 自动（推荐，默认） | 在真实 macOS 实机兼容性与弱网验收完成前，默认等价于「兼容模式」（Zlib / CopyRect / Raw），确保与 v0.12.0 行为一致；不会默认启用 MVS。 |
| 兼容模式 | 仅通告 Zlib、CopyRect、Raw（及必要伪编码），禁用新增像素编码，便于对比与排障。 |
| ZRLE 优先 | 优先通告标准 RFC 6143 ZRLE（16），适用于代码、终端、文本及标准 VNC 服务端；服务端不支持时可回退到 Zlib/Raw。 |
| Apple Thousands 优先（实验性） | 仅在识别为 Apple 屏幕共享（`RFB 003.889`）时优先通告 ARD Thousands（1002，RGB555 + Zlib）及 ZRLE，对标准 VNC 不发送 Apple 私有编码 ID。 |
| Apple 自适应画质（MVS，实验性） | 仅在识别为 Apple 屏幕共享（`RFB 003.889`）时优先通告 ARD MVS（1011，有损 8×8 DCT 增量与缓存编码），依次附带 `1002 > 16 > 6 > 1 > 0`；对标准 VNC 自动回退为 ZRLE 优先且绝不通告 `1011/1002`。是否被真实 macOS 选用取决于实机协议协商结果。 |

- 会话内切换编码策略会保存偏好并提示「下次连接生效」，可点击「立即重连以应用编码策略」显式重建连接，不自动中断当前会话；若此后发生自动重连或手动重连，新的编码偏好会统一在下次建连生效。
- 客户端声明某种编码不代表服务端实际选用。会话侧栏单独展示「实际观测编码」（尚未收到像素矩形时显示「暂未观测」）；仅当服务端实际发来 `1011` 矩形时才显示 `ARD MVS (1011)`。
- 收到 ARD Thousands（1002）时，侧栏在保留基础协商 `PixelFormat` 的同时明确标注「RGB555（ARD Thousands）」。收到 ARD MVS（1011）时，侧栏展示 `ARD MVS (1011)` 解码 P95 与本地渲染缓存命中率，折叠诊断区进一步展示阶段状态、量化代次、Full/Partial/Quant 计数、解码/变更/DCT 块数、协议缓存引用与槽位、本地渲染缓存命中/未命中、无效缓存/基线缺失计数及估算内存。
- 若启用 MVS / ARD Thousands / ZRLE 后发生归因于实验编码（`1011/1002/16`）或未知/未声明编码的协议解码错误，客户端会在当前逻辑会话内按编码归因分级/跳级降级（`1011 → ARD Thousands 优先`、`1002 → ZRLE 优先`、`16 → 兼容模式`，每级最多 1 次，共享重连预算），不改写用户已保存的偏好。关闭「自动重连」时不会自动重连，而是记录降级档位供手动点击「立即重连」使用；认证失败、基础编码异常与弱网超时不触发编码降级。
- 侧栏可展开「编码详情与诊断」，查看无损编码总压缩比（排除 CopyRect 与有损有状态 MVS）、解码 P95、各编码矩形数/字节占比/解码耗时，以及 RFB 应用层累计收发量与平均/峰值带宽（非整机系统流量）。

「呈现 FPS」限制当前输出的像素提取、Bitmap 应用及新画面呈现。「高级流量控制」中的「标准 RFB 请求 FPS」只控制增量请求频率。macOS 主动推送频率由服务端决定，静止画面可维持 0 FPS。会话侧栏分别显示请求、接收、呈现上限、应用和绘制 FPS，并显示实际流量、远端尺寸和色深。远端分辨率控制需要服务端能力与真实设备验证，当前候选在入口显示不可用及原因。 [呈现设计](docs/v0.16.0-rendering.md) · [分辨率调研](docs/v0.16.0-resolution-research.md)

会话失去网络或画面进展时，客户端将**传输连通性**与**画面链路健康**分开监测：
- **静止桌面保护**：静止桌面保持 0 FPS 与「正常（静止画面）」状态，仅移动本地鼠标指针、收到非像素控制报文或 MVS 量化/全跳过更新都不会触发刷新或重连。
- **分级自动恢复（L1–L4）**：检测到本地绘制/应用/发布停滞时，优先执行 L1 本地重绘或 L2 线程安全本地完整帧快照重建（不触发远端重传）；发送有意义键鼠交互后若远端推送停滞，先静默发起有界 L3 完整刷新（macOS 同步重订 `AutoFBUpdate 0x09`），仅在持续无有效像素更新且开启「自动重连」时升级至 L4 受控重连（复用最多 6 次、120 秒重连预算，不降级编码策略）。网络、推送或绘制异常不会永久锁死画面：即便自动恢复耗尽，仍保留最后可信画面并在新完整帧到达后自动恢复显示与输入。
- **手动「刷新画面」**：解除本地耗尽状态、立刻尝试从本地完整帧缓冲重建画面，同时发送合并后的远端完整刷新（及 Apple 推送重订），全程保留当前画面不黑屏，便于区分本地渲染与远端推流问题。
- 会话控制可随时点击「立即重连」或取消返回主页。首次连接失败和凭据失效会提示处理。

会话侧栏常驻显示「画面状态」与恢复摘要，并常驻展示「预计消耗（每分钟 MB/KB，采用十进制 SI 单位 `1 MB = 1,000,000 B`）」，在 Apple 推送模式下如实标注「Apple Push：服务端默认（降低帧率不改变服务端推送频率）」。展开详细诊断可查看「流量估算与累计（仅 VNC 连接）」（含跨自动重连连续累计的逻辑会话总字节及运营商流量可能更高的提示）、「自适应流量控制与矩形进度」（多维压力归因、Apple Push 能力状态、服务端显示范围面积降幅及大矩形接收进度 ETA）以及「画面链路与恢复诊断」。

「设置 → 传输质量」和会话控制弹窗的「高级流量控制」提供可选的软流量目标，支持「不限制 / 5 / 10 / 20 / 自定义 MB/分钟」。样本充分后，普通 RFB 会在用户允许的范围内调整增量请求帧率。达到服务端能力上限时，侧栏会提示预算不可达。

会话侧栏的「传输质量」显示当前瓶颈、最近一次调档及验证结果。App 切到后台时保留当前连接，待执行的自动重连在返回前台时继续。应用反馈的 DEBUG 日志包含像素复制原因和 Reader、捕获耗时。会话日志还记录主线程交接和重连时间线。

在已确认的 Apple 独立屏幕上，持续网络压力可能触发更小屏幕的建议。确认对话框列出切换前后的像素及面积降幅。网络恢复后可确认切回原屏幕。建议可在「高级流量控制」关闭。 [自适应设计](docs/v0.17.0-adaptive-design.md) · [协议能力](docs/v0.17.0-capability-matrix.md)

v0.15.2 停用待实机验证的 Apple Push 间隔、Request-Paced、区域订阅、弱网自动单屏、运行时编码切换及自动编码策略。已有偏好随覆盖安装保留，设置会显示停用原因。连接时可继续选择编码，也可在会话中手动选择远端显示器。Apple Screen Sharing 继续使用默认订阅。

「应用反馈」可以查看、复制和导出轮转日志。默认 WARN，排查流量、编码、冻结或重连时可临时切到 DEBUG，查看 `TRAFFIC`、`TRAFFIC_PRESSURE`、`TRAFFIC_CONTROL`、`DISPLAY_SCOPE`、`ENCODING_SWITCH`、`FRAME_HEALTH`、`FRAME_RECOVERY`、`APPLE_PUSH`、`FRAME_SYNC`、`RENDER`（含前台主线程无响应心跳）、`MVS`、`CODEC`、`QUALITY`、`HEALTH` 与 `INPUT_QUEUE` 受控诊断日志。主页的「设置 → 外屏诊断」可独立运行 HDMI 彩条和键鼠测试。

## 构建与验证

使用 JDK 17、Gradle 8.9、Android SDK 35，在仓库根目录运行与 CI 相同的命令（含单元测试、ArchUnit 分层守卫、Checkstyle、PMD、SpotBugs、JaCoCo 核心状态机覆盖率门禁及 Android Lint）：

```sh
gradle --no-daemon :app:qualityGate :app:assembleDebug
```

开发包位于 `app/build/outputs/apk/debug/app-debug.apk`。质量门禁涵盖单元、协议回环、Robolectric 窗口、架构检查、静态分析和核心模块覆盖率。测试 APK 的固定签名流程和实机检查见对应版本验收指南。

- v0.18.2 呈现调度与最终画面交付 · [设计](docs/v0.18.2-design.md) · [基准](docs/v0.18.2-benchmark.md) · [验证](docs/v0.18.2-validation.md) · [实机验收](docs/v0.18.2-device-acceptance.md)
- v0.18.1 像素资源与调档稳定性 · [设计](docs/v0.18.1-design.md) · [基准](docs/v0.18.1-benchmark.md) · [验证](docs/v0.18.1-validation.md) · [实机验收](docs/v0.18.1-device-acceptance.md)
- v0.18.0 像素流水线 · [设计](docs/v0.18.0-pixel-pipeline.md) · [基准](docs/v0.18.0-benchmark.md) · [验证](docs/v0.18.0-validation.md) · [实机验收](docs/v0.18.0-device-acceptance.md)
- v0.17.0 自适应引擎 · [基准](docs/v0.17.0-benchmark.md) · [验证](docs/v0.17.0-validation.md) · [实机验收](docs/v0.17.0-device-acceptance.md)
- v0.16.1 交互与诊断 · [会话设计](docs/v0.16.1-interaction-design.md) · [分辨率验证](docs/v0.16.1-resolution-validation.md) · [验收](docs/v0.16.1-validation.md)

- v0.16.0 呈现与分辨率 · [设计与恢复](docs/v0.16.0-rendering.md) · [分辨率调研](docs/v0.16.0-resolution-research.md) · [性能基准](docs/v0.16.0-benchmark.md) · [验收记录](docs/v0.16.0-validation.md) · [实机验收指南](docs/v0.16.0-device-acceptance.md)

- v0.15.1 代码质量与协议稳定性： [缺陷修复报告](docs/v0.15.1-review-fixes.md) · [状态所有权矩阵](docs/v0.15.1-state-ownership.md) · [架构重构报告](docs/v0.15.1-architecture-refactoring.md) · [质量门禁报告](docs/v0.15.1-quality-gates.md) · [回归测试矩阵](docs/v0.15.1-regression-tests.md) · [性能与长稳基准](docs/v0.15.1-benchmark.md) · [综合验证报告](docs/v0.15.1-validation.md) · [实机验收指南](docs/v0.15.1-device-acceptance.md)
- v0.15.0 自适应流量控制： [架构设计](docs/v0.15.0-traffic-control-design.md) · [Apple Push 协议调研](docs/v0.15.0-apple-push-research.md) · [运行时编码切换设计](docs/v0.15.0-encoding-switch-design.md) · [流量估算口径](docs/v0.15.0-traffic-estimation.md) · [性能基准报告](docs/v0.15.0-benchmark.md) · [自动化验证报告](docs/v0.15.0-validation.md) · [实机验收指南](docs/v0.15.0-device-acceptance.md)
- v0.14.1 画面冻结检测与自动恢复： [故障模型与基线审计](docs/v0.14.1-freeze-failure-model.md) · [架构设计](docs/v0.14.1-frame-recovery-design.md) · [自动化验证报告](docs/v0.14.1-validation.md) · [实机验收指南](docs/v0.14.1-device-acceptance.md)
- v0.14.0 MVS 架构、协议与基准： [MVS 架构设计](docs/v0.14.0-mvs-design.md) · [MVS 协议规范与握手差异分析](docs/v0.14.0-mvs-protocol.md) · [MVS 基准报告](docs/v0.14.0-benchmark.md) · [v0.14.0 验证报告](docs/v0.14.0-validation.md) · [v0.12.0–v0.14.0 实机验收指南](docs/v0.14.0-device-acceptance.md)
- 历史版本文档： [v0.13.0 编码架构设计](docs/v0.13.0-encoding-design.md) · [v0.13.0 编码基准报告](docs/v0.13.0-benchmark.md) · [v0.13.0 验证报告](docs/v0.13.0-validation.md) · [v0.12.0 验证报告](docs/v0.12.0-validation.md)

### 正式版本与覆盖安装

[v0.19.0 Release](https://github.com/sky0458/oppo-pad-mini/releases/tag/v0.19.0) 由主分支 Android CI 在完整质量门禁、Native 四 ABI / 16 KiB 对齐验证及固定证书签名通过后发布。使用 `external-vnc-v0.19.0.apk`，并可核对同页 `SHA256SUMS.txt`。该 APK 使用 Release 构建类型，采用用户明确要求的新固定 PKCS12 证书；旧证书安装需要一次性迁移，后续使用相同新证书可覆盖安装。临时开发签名 APK 不保证兼容。首次正式发布的自动化仅授权 v0.19.0，后续版本须显式更新发布条件；已存在 Release 或标签不得被覆盖或移动。最新候选的实机持续性能及物理输入延迟仍待验证，详情见 [验收说明](docs/v0.19.0-alpha5.2c2c5-final-acceptance.md)。

### 测试包与覆盖安装

用于在 Pad 上连续升级的文件叫 `external-vnc-test.apk`。可使用交付的同名文件，或从 GitHub Actions 主分支构建的 `external-vnc-test-apk` 产物中解压获取。包名和签名一致时，打开新 APK 更新即可保留应用数据。`external-vnc-dev-debug-apk` 供开发和 PR 验证，签名由各构建环境生成。

遇到签名冲突时先保留旧安装，检查旧包的证书指纹，并尽量找回对应密钥。原密钥无法找回时，切换到固定签名需要一次性卸载旧包，重新录入连接配置和密码。

本地构建完成后，在装有 Android SDK Build Tools 35.0.0 的环境中运行下面的命令。密钥使用新固定 PKCS12 文件（alias `externalvnc`），路径指向仓库外的受限文件。密码由环境变量提供，签名脚本在输出前校验证书指纹。

```sh
export EXTERNALVNC_TEST_KEYSTORE=/path/to/private/external-vnc-release.p12
read -r -s -p 'Keystore password: ' EXTERNALVNC_TEST_KEYSTORE_PASSWORD; echo
export EXTERNALVNC_TEST_KEYSTORE_PASSWORD
bash scripts/sign-test-apk.sh \
  app/build/outputs/apk/debug/app-debug.apk \
  app/build/outputs/apk/debug/external-vnc-test.apk
unset EXTERNALVNC_TEST_KEYSTORE_PASSWORD
```

仓库维护者在 GitHub 的 Settings → Environments 中创建 `android-test-signing`，将部署分支限制为 `main`，再把同一个 keystore 作为 Base64 写入该环境的 `EXTERNALVNC_TEST_KEYSTORE_B64` Secret，密码原文写入 `EXTERNALVNC_TEST_KEYSTORE_PASSWORD` Secret。两者都只配置到环境 Secrets，不提交 Git。已登录 GitHub CLI 且有环境管理权限时，可从持有密钥的可信机器执行下列命令。

```sh
base64 < "$EXTERNALVNC_TEST_KEYSTORE" | tr -d '\r\n' | \
  gh secret set EXTERNALVNC_TEST_KEYSTORE_B64 --env android-test-signing --repo sky0458/oppo-pad-mini
tr -d '\r\n' < /path/to/private/external-vnc-keystore-password.txt | \
  gh secret set EXTERNALVNC_TEST_KEYSTORE_PASSWORD --env android-test-signing --repo sky0458/oppo-pad-mini
```

固定证书公开 SHA-256 指纹：`b9f68f0f383440448b14e5419d60e3850caf61edb5b6b028692c8cdd1ace0078`。私钥和密码必须独立加密备份；不要重新生成或共享。

在新云环境中可恢复这份密钥的受限备份，也可直接使用 Actions 签好的 APK。每次对外分发新的测试版本时递增 `versionCode`。

## 代码与后续阶段

连接管理使用 Material 3。`ConnectionsActivity` 管理配置和设置，`ViewerActivity` 承载会话与输入。`ProfileService` 管理配置，`SessionService` 在开始连接时读取参数并维护运行状态。`domain/` 负责输入权限、编码降级状态及配置规则。RFB Socket、认证、像素解码器（`codec/`，含 `codec/ard/mvs/`）和编码策略（`quality/`）实现在 `repo/manager/rfb/`，配置及凭据实现在 `repo/database/`。覆盖安装沿用现有启动入口和无障碍组件标识。 [AGENTS.md](AGENTS.md)

当前支持局域网和 Tailscale 跨网连接、Pad 显示及可选外屏。当前协议实现支持 RFB 3.3、3.7、3.8 和部分 Apple 扩展，像素编码支持 Raw（0）、CopyRect（1）、Zlib（6）、ZRLE（16）、实验性 Apple ARD Thousands（1002）及实验性 Apple ARD MVS（1011）。真实 macOS Screen Sharing 对 ZRLE、ARD Thousands 与 ARD MVS 的实际选用情况及协议握手前置条件需通过实机验收确认（详见 [v0.14.0 MVS 协议规范](docs/v0.14.0-mvs-protocol.md)）。后续阶段包括实机弱网与 macOS 统一验收、会话内动态画质/编码评估及 ColorOS 外设快捷键覆盖。TLS、VeNCrypt、Apple 认证类型 33/35/36，以及 Tight、ARD Gray16/Halftone、H.264/HEVC 编码仍待实现。

## 开源依据与许可证

- 标准 RFB 报文、ZRLE（§7.7.6）与 Apple DH 扩展。 [RFC 6143](https://www.rfc-editor.org/rfc/rfc6143) · [RFB 扩展规范](https://github.com/rfbproto/rfbproto/blob/master/rfbproto.rst)
- 会话、画面与输入职责划分。 [AVNC 架构说明](https://github.com/gujjwal00/avnc/blob/1e209d630d106d1901f6d8bec671da6c41c2f18a/app/src/main/java/com/gaurav/avnc/Architecture.kt)
- Android Material 3 组件，采用 Apache-2.0 许可证。 [Material Components for Android](https://github.com/material-components/material-components-android)
- Android 多屏窗口、移动端输入和 Apple 显示器 / ARD Thousands（1002）/ ARD MVS（1011）扩展。 [Presentation](https://developer.android.com/reference/android/app/Presentation) · [DroidVM](https://github.com/Droid-VM/DroidVM) · [noVNC-ARD (`d699293`)](https://github.com/peetinc/noVNC-ARD/tree/d699293635083c9e0c30c8f9480993865653772a)
- 跨网连接参考 CrossDesk 和 MiniRTC 对连接建立、直连优先与中继回退的处理。Pad 端通过 Android VPN 使用独立安装的 Tailscale。 [CrossDesk](https://github.com/kunkundi/crossdesk/tree/57208a4504188303925b49df5c755a87143f752b) · [MiniRTC](https://github.com/kunkundi/minirtc/tree/3eff9f0f73) · [Tailscale](https://github.com/tailscale/tailscale)

本仓库整体采用 MIT 许可证（[LICENSE](LICENSE)）；其中依据 `noVNC-ARD`（`d699293635083c9e0c30c8f9480993865653772a`）实现的 `ArdThousandsDecoder.java`、`codec/ard/mvs/` 下的 MVS 生产代码及对应测试向量文件作为 MPL 2.0 覆盖文件保留 MPL 2.0 Exhibit A 声明与源码分发义务，其余独立代码（含按 RFC 6143 独立实现的 `ZrleDecoder.java`）沿用 MIT 许可证。详见 [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) 与 [LICENSES/MPL-2.0.txt](LICENSES/MPL-2.0.txt)。

### 统一像素通路（UVPP，测试候选）

[架构、ADB 复验和准入条件](docs/v0.20.2-uvpp.md) 说明如何验证共享像素池、直接绘制和 GPU 混合解码。在「设置 → 像素后端」开启「Vulkan 零拷贝（UVPP，实验）」并断开重连；无需 ADB，默认关闭。起始远端桌面过大时先保留兼容路径；同一会话切到符合预算的几何会重新尝试准入。以日志实际 `DIRECT_SSBO` 为准，不以开关状态代替。手机的离屏逐像素比对不等于 OPPO Pad Mini 或 HDMI 性能验收。

### 0.20.2 视频性能采样

连接后将「应用反馈」的日志级别调到 DEBUG，打开「性能诊断（限时采样）」。选择时长，再选远端视频的全屏、小窗或其他场景。不确定时选「混合或不确定」。场景由操作者标记。切换视频显示方式后，用「标记当前场景（继续采样）」记录分界，每次采样最多 64 个标记（含开始）。重新开始会替换上次采样，先结束并导出。

30、60、120 秒采样用于分阶段分析。120 分钟持续采样用于观察长时稳定性，可提前停止。先热身，再分别保留每种场景至少三个完整 60 秒稳定区间。记录相同的片源、分辨率、网络、输出刷新率和系统显示帧率。建议另存本次运行日志，用下列命令合并重叠的 30 秒摘要。

```sh
python3 scripts/analyze-performance.py capture.txt --overlap history.txt --format windows > windows.csv
```

查看 `eligible` 为 True 的窗口，按会话、输出版本和场景分组。跨场景窗口标为 TRANSITION，旧导出没有标签时为 UNLABELLED。分别采集「4K 原画质」和「4K 流畅」时，核对日志中的 `renderProfile`、`presentationLimitFps` 和 Vulkan 的 `surfaceExtent`。每秒 GPU 接受的有效提交数描述客户端提交情况，实际显示帧率需要独立测量。

诊断中的 `largeRead` 和 `largeDecode` 分别记录大矩形的收包与解码耗时。`QUALITY` 的 `decodeScope=rectangleSum` 以每次更新内的矩形解码耗时之和计量。`NATIVE_MVS_PROFILE` 中的 `blockTiles` 和 `mixedBlockTiles` 可用于确认大帧走并行块解码。报告中的 `changedNativeCommits`、`lastSourceSequence`、`lastAcknowledgedSource` 和分带计数用于区分解码提交、分带合并与输出确认。移动网络下的半屏错时、主机对照和验收命令见 [v0.20.2 验收记录](docs/v0.20.2-validation.md#第三轮半屏错时与移动网络)。

### 0.20.4 能效与恢复

「设置 → 显示 → 高温保护（本机呈现）」默认关闭。开启后，系统报告严重发热时只限制本机呈现上限（最多 30 帧），不会改变远端分辨率、编码或色彩。温度连续 30 秒处于正常或轻度后自动解除；系统不提供温控信号时不启用限制。连接页的「画质」状态可查看限制和恢复原因。原画质满载验收应关闭此开关，另测高温策略，不混算。

静态或后台减少非关键状态刷新，协议解码、真实画面更新、输入与恢复仍有独立路径。前台恢复日志区分 `ORDINARY` 和 `RECONNECT`，`APPLICATION_OUTPUT_PROOF` 是当前输出的应用绘制或提交证据，不是物理屏幕响应。弱网自适应仍以用户已选设置为准，默认网络回调不代表已发生 Tailscale 直连/DERP 切换。外接功率计、同场网络及物理屏幕验收见[能效规程](docs/v0.20.4-efficiency-validation.md)。

### 0.21.0 Windows RDP（签名测试候选）

仅含 RDP 模块的候选包显示「新增 RDP 连接」。使用可信 Windows 主机与 NLA；默认验证系统证书链和主机名，或在添加配置前独立核对 SHA‑256 指纹。现有 Mac/VNC 配置不变。基础 RDP 画面限 1080p，Windows、Pad 和 HDMI 放行判据参见 [RDP 验收](docs/v0.21.0-rdp-validation.md)。

### Apple 高性能屏幕共享（研究中，暂不可用）

本分支仅实现了独立的登录准入、有界压缩单元队列及解码交接规则，验证范围限于合成输入和记录型解码替身。尚未接通 Apple 的 High Performance 协议，不会开放媒体通道或出现在连接选项中，现有 VNC 和 RDP 不变。见[登录准入](docs/hp-media-admission.md)、[单元队列](docs/hp-access-unit-queue.md)和[解码交接](docs/hp-video-decode-handoff.md)。

独立的[本地视频诊断 APK](docs/hp-android-media-proof.md) 可在 Android 上用内置自生成视频检查真实解码、代次隔离和重建；不使用任何远端会话，亦不是 Apple High Performance 客户端。

感谢 [Open Screen Sharing](https://github.com/nekohasekai/open-screen-sharing) 的作者和贡献者为此方向提供启发。本分支的准入代码和测试均独立编写，未使用其源码或生成的绑定，也不隶属于该项目或 Apple。
