# OPPO Pad Mini · 远程桌面

在 Android 平板上通过 VNC 操作家里的 Mac。打开应用，填写 Mac 的局域网地址，远端桌面就显示在当前屏幕上。接入独立 HDMI 显示器后，可以把同一会话的画面移到外屏，继续用 Pad 控制。应用使用 Android 标准接口，最低支持 Android 8.0（API 26）。

## 在 Pad 上连接 Mac

1. 在 Mac 的「系统设置 → 通用 → 共享 → 屏幕共享」开启共享，并授权要登录的本地用户。终端命令 `id -un` 可以查看当前用户的短用户名。
2. 让 Pad 和 Mac 接入同一局域网。已经通过 WireGuard 或 ZeroTier 互通的设备也可以使用隧道内地址。RFB 画面和输入采用明文传输，请将 TCP 5900 留在可信网络内。
3. 安装固定签名的 `external-vnc-test.apk`。在 VNC 管理页点右下角的 `+`，填写主机、端口（默认 5900）和认证方式，再保存。需要时可拖动 `+` 调整位置。
4. 点击连接卡片发起连接。缺少凭据时，按提示补填并重试。连接成功后进入远程画面，右上角的齿轮打开会话控制，键盘图标打开 87 键远端键盘。返回时确认断开即可回到管理页。

| 认证方式 | 适用配置 |
| --- | --- |
| 自动 | 根据填写的凭据和服务端声明的能力选择认证。 |
| Mac 账号密码 | macOS 屏幕共享的本地短用户名和登录密码，使用 Apple DH（类型 30，AES-ECB）。 |
| Mac 账号（CBC 兼容） | 针对使用不同加密格式的服务端测试 Apple DH 登录。 |
| VNC 专用密码 | 在 Mac 单独开启 VNC 密码控制后使用。标准类型 2 认证使用密码的前 8 个字节。 |

主页可以按名称或地址搜索。连接卡片的菜单提供编辑、设为默认和删除。左侧抽屉的「设置」包含帧率、画质、触控、鼠标、无障碍和诊断选项。

在配置表单开启「在此设备上加密保存密码」可记住密码。编辑有已存密码的连接时，保持开关开启并留空可沿用。关闭开关并保存会清除该连接的已存密码。补填框中的凭据仅用于本次连接。密文与配置 ID 绑定，密钥由 Android Keystore 保管。重装或清除应用数据后需要重新录入。

若看到 `AUTH_REQUIRED`，按界面标出的字段填写。Mac 账号认证使用本地短用户名和 Mac 登录密码，VNC 专用密码使用服务端独立配置的密码。服务端拒绝、认证方式不兼容和网络失败会分别提示。

## 本地显示与远端显示器

| 操作 | 画面和会话 |
| --- | --- |
| 默认连接 | 「本地显示」为「当前屏幕（Pad）」。连接时无需接入 HDMI。 |
| 插入或切换 HDMI | 插入后继续显示在原屏幕。在「本地显示」选中外屏并点「使用此屏」，待窗口成功打开后，Pad 切为全屏触控板。外屏可显示为独立窗口时才会列出。 |
| 回到 Pad | 选择「当前屏幕（Pad）」并点「使用此屏」，或拔下正在使用的外屏。已有画面、光标位置和远端连接继续使用。 |
| 横竖屏旋转 | 保留会话和已选本地输出。窗口重建后会请求完整刷新，静止桌面也能恢复。应用进程退出后需重新连接。 |
| 选择 Mac 的屏幕 | 在「远端显示器」选择服务端提供的显示器。Apple 屏幕共享支持时使用 `DisplayInfo` 和 `SetDisplay`，普通 VNC 可按 `ExtendedDesktopSize` 布局、手动区域或左右半幅裁切组合桌面。 |

「画面」可选适应、裁切铺满和拉伸。适应模式可能留有黑边。画面、光标和直接触控使用同一套视口坐标，选中远端组合桌面的子区域时也会带上区域偏移。「远端分辨率」需要服务端支持 `SetDesktopSize`，macOS 内置屏幕共享可在 Mac 系统设置中调整分辨率。

## 触摸、实体键鼠与快捷键

| 输入方式 | 操作 |
| --- | --- |
| 直接触控（Pad 默认） | 轻点当前位置单击左键，单指拖动按住左键，长按点击右键，双指上下滑动滚动。黑边上的起点会被忽略。 |
| 触控板 | 单指相对移动或轻点左键，长按后拖动，双指轻点右键或上下滚动。「设置」可指定默认模式，会话控制可切换当次模式。使用外屏时 Pad 自动使用触控板。 |
| 实体鼠标 | 默认尝试 Android Pointer Capture。捕获时使用相对位移。释放或系统拒绝捕获时，在 Pad 桌面按指针位置操作，使用外屏时在 Pad 控制区内相对移动。用手指点齿轮可以释放捕获。 |
| 实体键盘 | 控制区获得焦点后转发字母、功能键、方向键和 Ctrl、Alt、Shift、Meta 等修饰键。可从菜单进入系统无障碍设置，启用本应用的按键过滤。Android、ColorOS 和其他无障碍服务决定哪些组合键会交给应用。 |
| 屏幕键盘 | `⌨` 在下半屏打开 ANSI 87 键布局。修饰键点按锁存，输入下一键后释放。上半屏继续使用当前触摸模式。 |

打开本地菜单、进入其他窗口、切换输出或断开时，会取消当前手势，并在连接可用时释放远端已按下的键和鼠标按钮。连接配置、密码框和本地弹窗接收本地输入。

## 帧率与诊断

- 请求帧率上限默认为 30 FPS，可在设置或会话控制中选择 60 或 90 FPS。变化 FPS 统计实际收到的画面更新，静止桌面的读数会降低。
- 客户端支持 zlib、Raw、CopyRect、DesktopSize 和 ExtendedDesktopSize。默认使用 16 位 RGB565，在「设置」关闭省流画质后，下次连接使用 32 位原彩。鼠标速度、滚动倍率和光标大小均可调整。
- 黑屏时可在会话控制中点「重绘」请求完整更新。主页的「设置 → 外屏诊断」可独立运行 HDMI 彩条和键鼠测试。
- 「应用反馈」可查看、复制、导出轮转日志，并即时切换级别。默认 WARN，设置跨重启保留。排查连接、解码或帧率时可选 DEBUG 再复现。日志写入应用私有目录，导出使用系统文件选择器。

## 构建与验证

使用 JDK 17、Gradle 8.9、Android SDK 35，在仓库根目录运行与 CI 相同的命令。

```sh
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

开发包生成在 `app/build/outputs/apk/debug/app-debug.apk`。单元测试覆盖坐标换算、触摸、日志和认证。回环 RFB 服务端验证实际帧请求、输入顺序和断开时的释放报文。Robolectric 测试在模拟 Android 窗口上连接桌面、切换输出和重建 Activity。

实机验收时，用 Pad 连同一局域网的 Mac，检查横竖屏、接入与拔下 HDMI、鼠标捕获和系统保留快捷键。记录 Pad 型号、ColorOS 与 macOS 版本、使用的认证方式和具体组合键。Mac 双屏私有扩展、ColorOS 独立外屏与物理键鼠的兼容性取决于设备。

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

第一阶段交付局域网 Pad 显示和可选外屏。后续阶段包括 IPv6 优先的跨网直连与打洞、回退链路、30 FPS 实机流畅度优化，以及 ColorOS 外设快捷键覆盖。当前协议实现支持 RFB 3.3、3.7、3.8 和部分 Apple 扩展。TLS、VeNCrypt、Apple 认证类型 33/35/36，以及 Tight、ZRLE、H.264 编码仍待实现。

## 开源依据与许可证

- 标准 RFB 报文与 Apple DH 扩展。 [RFC 6143](https://www.rfc-editor.org/rfc/rfc6143) · [RFB 扩展规范](https://github.com/rfbproto/rfbproto/blob/master/rfbproto.rst)
- 会话、画面与输入职责划分。 [AVNC 架构说明](https://github.com/gujjwal00/avnc/blob/1e209d630d106d1901f6d8bec671da6c41c2f18a/app/src/main/java/com/gaurav/avnc/Architecture.kt)
- Android Material 3 组件，采用 Apache-2.0 许可证。 [Material Components for Android](https://github.com/material-components/material-components-android)
- Android 多屏窗口、移动端输入和 Apple 显示器扩展。 [Presentation](https://developer.android.com/reference/android/app/Presentation) · [DroidVM](https://github.com/Droid-VM/DroidVM) · [CrossDesk](https://github.com/kunkundi/crossdesk) · [noVNC-ARD](https://github.com/peetinc/noVNC-ARD)

本仓库的 Java RFB 客户端独立实现，项目采用 MIT 许可证。 [LICENSE](LICENSE)
