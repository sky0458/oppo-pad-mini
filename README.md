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
| 横竖屏旋转 | 保留会话、本地输出和所选远端屏幕。窗口重建后会请求完整刷新，静止桌面也能恢复。应用进程退出后需重新连接。 |
| 选择 Mac 的屏幕 | 新会话收到多屏布局后，默认选择「远端显示器」菜单中的「显示器 1」。Apple 屏幕共享支持时使用 `DisplayInfo` 和 `SetDisplay`，普通 VNC 根据 `ExtendedDesktopSize` 布局裁切。单屏或缺少多屏布局时显示服务端画面，菜单也可选完整桌面、手动区域或左右半幅。 |

「画面」可选适应、裁切铺满和拉伸。适应模式可能留有黑边。画面、光标和直接触控使用同一套视口坐标，选中远端组合桌面的子区域时也会带上区域偏移。「远端分辨率」需要服务端支持 `SetDesktopSize`，macOS 内置屏幕共享可在 Mac 系统设置中调整分辨率。

远程页右上角的齿轮和键盘按钮默认使用 50% 不透明度。「设置 → 画面 → 右上角按钮不透明度」可设为 20%–100%，下次连接生效。

## 触摸、实体键鼠与快捷键

| 输入方式 | 操作 |
| --- | --- |
| 直接触控（Pad 默认） | 轻点当前位置单击左键，单指拖动按住左键，长按点击右键，双指上下滑动滚动。黑边上的起点会被忽略。 |
| 触控板 | 单指相对移动或轻点左键，长按后拖动，双指轻点右键或上下滚动。「设置」可指定默认模式，会话控制可切换当次模式。使用外屏时 Pad 自动使用触控板。 |
| 实体鼠标 | 默认尝试 Android Pointer Capture。捕获时使用相对位移。释放或系统拒绝捕获时，在 Pad 桌面按指针位置操作，使用外屏时在 Pad 控制区内相对移动。用手指点齿轮可以释放捕获。 |
| 实体键盘 | 控制区获得焦点后转发字母、功能键、方向键和 Ctrl、Alt、Shift、Meta 等修饰键。可从菜单进入系统无障碍设置，启用本应用的按键过滤。Android、ColorOS 和其他无障碍服务决定哪些组合键会交给应用。 |
| 屏幕键盘 | `⌨` 在下半屏打开 ANSI 87 键布局。修饰键点按锁存，输入下一键后释放。上半屏继续使用当前触摸模式。 |

打开本地菜单、进入其他窗口、切换输出或断开时，会取消当前手势，并在连接可用时释放远端已按下的键和鼠标按钮。连接配置、密码框和本地弹窗接收本地输入。

在「设置 → 输入」可分别调整双指滚动速度和鼠标滚轮速度。双指滚动默认 4×，可调 0.5×–8×，同时用于直接触控和触控板。

## 传输质量与恢复

「设置 → 传输质量」配置下次连接。会话控制中也能修改模式、帧率上限和自动重连，立即应用并保存选择。

| 模式 | 初始 FPS | 自动调档范围 | 下次连接默认色深 |
| --- | ---: | --- | --- |
| 自动适应（新安装默认） | 30 | 5–60，高级上限 90 | RGB565 / 16 bpp |
| 高清 | 60 | 15–60，高级上限 90 | RGB888 / 32 bpp，24 位有效色彩 |
| 均衡 | 20 | 10–30 | RGB565 / 16 bpp |
| 弱网 | 10 | 5–15 | RGB565 / 16 bpp |

手动固定帧率支持 5、10、15、20、30、60、90 FPS。升级时保留旧版明确保存的 30、60 或 90 FPS 和色彩偏好。要启用自适应，选择「自动调节帧率」。色彩可跟随模式，也可手选。新设的色彩在下次新建会话时生效，自动重连沿用当前会话色彩。

普通 VNC 使用增量请求，帧率目标控制请求频率。macOS 使用主动推送时，帧率目标控制本地绘制，推送频率由服务端决定。静止画面可以维持 0 FPS。会话控制分别显示接收、应用、绘制 FPS，以及实际传输量、远端尺寸和色深。远端分辨率调整需要服务端声明 `ExtendedDesktopSize`。使用 macOS 内置屏幕共享时，可在 Mac 系统设置调整分辨率。 [Apple 更新协议参考](https://github.com/peetinc/noVNC-ARD/blob/d699293635083c9e0c30c8f9480993865653772a/ard/ard-patch.js#L951)

会话失去网络进展时，可点「刷新画面」发起完整刷新。静止桌面按需等待增量更新。有交互或同步异常时，客户端会检查协议和 Socket 进展，再决定是否探测或恢复。已登录的会话遇到可恢复故障时默认重连，最多 6 次、120 秒。重连期间保留已有窗口，旧画面会标记为过期，键鼠在完整新画面应用后恢复。会话控制可立即重连，也可取消并返回主页。首次连接失败和凭据失效会提示处理。

会话侧栏可展开详细诊断。「应用反馈」可以查看、复制和导出轮转日志。默认 WARN，排查卡帧或重连时可临时切到 DEBUG，查看帧同步、质量调档、健康检测和输入队列。主页的「设置 → 外屏诊断」可独立运行 HDMI 彩条和键鼠测试。

## 构建与验证

使用 JDK 17、Gradle 8.9、Android SDK 35，在仓库根目录运行与 CI 相同的命令。

```sh
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

开发包生成在 `app/build/outputs/apk/debug/app-debug.apk`。单元测试覆盖坐标换算、触摸、日志、认证和 IPv6 优先拨号。回环 RFB 服务端验证实际帧请求、输入顺序和断开时的释放报文，以及 IPv4 回退后的单次认证。Robolectric 测试覆盖 VPN DNS 和 Socket 绑定、旧配置迁移、连接管理、输出切换和 Activity 重建。

实机验收覆盖局域网、弱网、重连、横竖屏与 HDMI 热插拔。报告包含自动化验证、回环基准和 Pad/Mac 的实测步骤。 [v0.12.0 验证报告](docs/v0.12.0-validation.md)

### 测试包与覆盖安装

用于在 Pad 上连续升级的文件叫 `external-vnc-test.apk`。可使用 Codex 交付的同名文件，或从 GitHub Actions 主分支构建的 `external-vnc-test-apk` 产物中解压获取。包名和签名一致时，打开新 APK 更新即可保留应用数据。`external-vnc-dev-debug-apk` 供开发和 PR 验证，签名由各构建环境生成。

遇到签名冲突时先保留旧安装，检查旧包的证书指纹，并尽量找回对应密钥。原密钥无法找回时，切换到固定签名需要一次性卸载旧包，重新录入连接配置和密码。

本地构建完成后，在装有 Android SDK Build Tools 35.0.0 的环境中运行下面的命令。密钥使用上次 Codex 测试包对应的 Android debug keystore，路径指向仓库外的受限文件。签名脚本在输出前校验证书指纹。

```sh
export EXTERNALVNC_TEST_KEYSTORE=/path/to/private/debug.keystore
bash scripts/sign-test-apk.sh \
  app/build/outputs/apk/debug/app-debug.apk \
  app/build/outputs/apk/debug/external-vnc-test.apk
```

仓库维护者在 GitHub 的 Settings → Environments 中创建 `android-test-signing`，将部署分支限制为 `main`，再把同一个 keystore 作为 Base64 写入该环境的 `EXTERNALVNC_TEST_KEYSTORE_B64` Secret。已登录 GitHub CLI 且有环境管理权限时，可从持有密钥的可信机器执行下列命令。

```sh
base64 < "$EXTERNALVNC_TEST_KEYSTORE" | tr -d '\r\n' | \
  gh secret set EXTERNALVNC_TEST_KEYSTORE_B64 --env android-test-signing --repo sky0458/oppo-pad-mini
```

在新云环境中可恢复这份密钥的受限备份，也可直接使用 Actions 签好的 APK。每次对外分发新的测试版本时递增 `versionCode`。

## 代码与后续阶段

连接管理使用 Material 3。`ConnectionsActivity` 管理配置和设置，`ViewerActivity` 承载会话与输入。`ProfileService` 管理配置，`SessionService` 在开始连接时读取参数并维护运行状态。`domain/` 负责输入权限及配置规则。RFB Socket 和认证实现在 `repo/manager/rfb/`，配置及凭据实现在 `repo/database/`。覆盖安装沿用现有启动入口和无障碍组件标识。 [AGENTS.md](AGENTS.md)

当前支持局域网和 Tailscale 跨网连接、Pad 显示及可选外屏。后续阶段包括 30 FPS 实机流畅度优化及 ColorOS 外设快捷键覆盖。当前协议实现支持 RFB 3.3、3.7、3.8 和部分 Apple 扩展。TLS、VeNCrypt、Apple 认证类型 33/35/36，以及 Tight、ZRLE、H.264 编码仍待实现。

## 开源依据与许可证

- 标准 RFB 报文与 Apple DH 扩展。 [RFC 6143](https://www.rfc-editor.org/rfc/rfc6143) · [RFB 扩展规范](https://github.com/rfbproto/rfbproto/blob/master/rfbproto.rst)
- 会话、画面与输入职责划分。 [AVNC 架构说明](https://github.com/gujjwal00/avnc/blob/1e209d630d106d1901f6d8bec671da6c41c2f18a/app/src/main/java/com/gaurav/avnc/Architecture.kt)
- Android Material 3 组件，采用 Apache-2.0 许可证。 [Material Components for Android](https://github.com/material-components/material-components-android)
- Android 多屏窗口、移动端输入和 Apple 显示器扩展。 [Presentation](https://developer.android.com/reference/android/app/Presentation) · [DroidVM](https://github.com/Droid-VM/DroidVM) · [noVNC-ARD](https://github.com/peetinc/noVNC-ARD)
- 跨网连接参考 CrossDesk 和 MiniRTC 对连接建立、直连优先与中继回退的处理。Pad 端通过 Android VPN 使用独立安装的 Tailscale。 [CrossDesk](https://github.com/kunkundi/crossdesk/tree/57208a4504188303925b49df5c755a87143f752b) · [MiniRTC](https://github.com/kunkundi/minirtc/tree/3eff9f0f73) · [Tailscale](https://github.com/tailscale/tailscale)

本仓库的 Java RFB 客户端独立实现，项目采用 MIT 许可证。 [LICENSE](LICENSE)
