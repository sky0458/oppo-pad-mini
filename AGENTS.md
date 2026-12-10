# OPPO Pad Mini 协作规范

这份规范适用于整个仓库。子目录的 `AGENTS.md` 可以补充或收紧本地约束，共用规则在这里维护。动手前先读相关入口、调用方、测试和构建配置，再确定最小的可验证改动。

## 项目目标与术语

本项目是面向 Android 平板的开源 VNC 客户端，重点支持 macOS 屏幕共享。冷启动进入连接管理，连接后在远程页操作。当前屏幕为默认输出。用户可以在多显示器环境选择独立外屏，切换本地输出沿用同一 VNC 会话。

| 术语 | 含义 |
| --- | --- |
| 本地输出 | Android 上承载远端画面的窗口。当前屏幕使用 Activity，独立外屏使用 `Presentation`。 |
| 远端显示器 | VNC 服务端提供的屏幕或布局。在本地切换输出和在远端选屏是两个操作。 |
| 呈现 FPS | 默认目标 30 FPS。限制本地像素提取、Bitmap 应用和新画面呈现，以当前输出刷新率为上界。接收、应用和绘制帧率各自度量。 |
| 请求 FPS | 默认目标 30 FPS。限制标准 RFB 的增量请求频率，可独立配置。Apple 默认推送由服务端决定频率。 |

## 工具链与源码布局

构建参数以 [`app/build.gradle`](app/build.gradle)、[`build.gradle`](build.gradle) 和 [Android CI](.github/workflows/android.yml) 为准。当前使用 Java 17、Gradle 8.9 和 Android SDK 35，最低支持 API 26。使用新 Android API 时检查版本守卫和低版本行为。

| 目录 | 职责 |
| --- | --- |
| `app/src/main/java/io/github/externalvnc` | Java 主源码。`app/` 保留 Android 组件原名、进程级组装和共享诊断入口。 |
| `app/src/main/res` | Android 字符串与资源。新加或改写的可翻译界面文案放入字符串资源。 |
| `app/src/test` | JVM 单元测试、本地 RFB 服务端替身与 Robolectric 窗口测试。 |

## 代码分层与调用规则

业务调用固定为 **Controller → Service → Domain → Repo**。以下为 `io.github.externalvnc` 下的目标目录。按实际功能建立包，迁移时同步更新调用方、测试和 Android 组件声明。

| 层与目录 | 职责 | 项目中的例子 |
| --- | --- | --- |
| **Controller** `controller/` | 接收 Android 界面、生命周期和设备输入事件，转换为用例参数。调用 Service 后，将状态和结果渲染到界面。View、`Presentation` 和手势识别属于界面适配。 | `ViewerActivity` 使用 `ExternalPresentation` 等界面构件。`VncKeyboardAccessibilityService` 是独立的系统输入入口。 |
| **Service** `service/` | 编排完整用例，协调一个或多个 Domain，管理后台任务、取消和重连流程，并向 Controller 发布用例状态。 | 连接或断开、切换配置、提交输入事件。 |
| **Domain** `domain/` | 实现业务规则和状态转换，通过 Repo 契约读取或提交数据。保持纯 Java，便于独立验证。 | 会话状态转换、输入转发条件、远端视口坐标规则、配置校验。 |
| **Repo** `repo/` | 定义对 Domain 暴露的能力契约。实现层负责与存储或外部系统交互，处理序列化、协议、资源和底层错误。 | `ProfileRepository`、`CredentialVault`、`RfbClient` 分别按下表归位。 |

| Repo 子目录 | 职责 |
| --- | --- |
| `repo/database/` | 本地持久化，包含数据库、`SharedPreferences` 和文件。负责存储格式、迁移和读写。连接配置和由 Android Keystore 保护的密码存储归这里。 |
| `repo/http/` | HTTP 接口客户端，负责请求、响应转换和 HTTP 错误。当前项目按实际 HTTP 需求引入。 |
| `repo/manager/` | 非 HTTP 的外部能力适配。`RfbClient` 和 `AppleDhAuth` 同属 `repo/manager/rfb/` 的 RFB 适配组件，负责 Socket、握手、认证与报文编解码。控制面保持纯 Java；可选 Native 性能内核通过该组件内部的 JNI 边界调用，保留 JVM 参考路径。 |

- 每层只调用直接下一层的业务入口，**禁止跨层、反向和同级调用**。需要多个领域能力时，将组合流程定义为一个 Service 用例，由该 Service 直接编排所需的 Domain。`database`、`http`、`manager` 平级，各自访问外部系统，彼此之间禁止调用。
- 同级约束以独立业务组件为边界。View 和协议编解码等内部实现归所属组件，其入口仅供该组件使用。
- Domain 依赖 `repo/` 的契约。应用启动时统一绑定契约与具体实现。组装代码仅创建和连接对象；Repo 的实现类和底层类型留在各自的实现目录。
- 返回值、状态和异步事件沿相邻边界向上传递。下层通过调用方提供的契约交付结果，禁止直接调用上层具体组件。Controller 内的 View 只展示状态或上报界面事件。Activity 和无障碍服务分别调用 Service，避免两个入口互相转发业务请求。
- 评审时检查导入、构造依赖和实际调用。通过接口、委托或事件转发也须遵守同样的边界。跨层数据采用明确的数据类型，Android 窗口、Socket 和存储实现对象留在其所属层。
- 连接管理负责配置和凭据的持久化。会话启动时读取配置快照，管理页只观察连接状态，远程页订阅画面和输入状态。补填凭据仅在当前逻辑会话内使用，可供自动重连复用。会话结束、认证失败或重连预算耗尽时清理引用。

## 设计、编码与重构

- 同一会话的画面、光标和输入坐标应共用一套视口定义。改动连接、呈现或输入时，复用已有帧缓冲、渲染和事件处理能力。
- 让每个可变状态有明确的所有者。网络 I/O 和帧解码在后台执行，View 更新在主线程执行。合并帧或鼠标移动时保留增量更新所依赖的画面状态，以及按键和按钮的事件顺序。
- 在切屏、失焦、断开和重连路径检查资源归属。释放废弃窗口、Socket 与输入状态，避免旧会话的异步回调更新新会话。能继续发送时，成对补发已按下键和按钮的抬起事件。
- 沿用现有 Java 四空格缩进和命名习惯。用类型、名称和单位说清含义。对协议差异、线程约束和非显然的接口契约写有用的注释。格式调整限于当前改动。
- 按可独立验证的行为做小步重构。纯重构保留可观察行为、已有配置和协议兼容性。涉及行为改动时单独写明影响范围。新抽象应解决具体的复用或状态管理问题。

## 协议、权限与隐私

- 标准 RFB 行为以 [RFC 6143](https://www.rfc-editor.org/rfc/rfc6143) 为依据。对 Apple 等服务端扩展记录依据和已验证环境，通过协商启用，并覆盖回退路径。校验网络输入的长度、尺寸和坐标，再分配内存、解码或写入帧缓冲区。
- 跨网访问使用经过身份验证的加密链路，优先可用的 IPv6 直连，保留 IPv4 和中继回退。连接诊断区分端点地址族和实际传输路径。Apple DH 与 VNC 密码用于会话认证，画面和输入的传输保护由加密链路提供。
- 保存密码复用 `CredentialVault` 和 Android Keystore。诊断日志只记录必要的状态和指标，避开凭据和按键内容，导出前脱敏。测试使用虚构账号和测试地址。
- 无障碍转发由用户在系统设置启用，限 App 前台、会话已连接且远端控制区获得焦点时使用。本地菜单和密码输入保留本地按键。系统保留快捷键的覆盖率以 ColorOS 实机结果为准。

## 业务异常与日志

- 在业务边界用 `BusinessException` 的稳定错误码表达操作失败，并保留可用的原始 cause。Controller 根据错误码展示资源文案。异步操作通过类型化结果上报，最终处理入口负责记录一次。
- 应用诊断统一写入进程共享的 `AppLog`。默认 WARN，用户在「应用反馈」选择的级别即时生效并跨重启保存。使用 DEBUG 记录协议和性能细节，INFO 记录生命周期和连接状态，WARN 记录可恢复失败，ERROR 记录未预期故障。
- 诊断消息只使用受控字段。异常日志允许错误码、异常类型和调用位置。日志文件、预览、复制和导出共用同一脱敏口径。常规文件 I/O 在后台执行。

## 测试与验收

在仓库根目录使用与 CI 一致的工具链。应用代码改动用以下命令验证，纯文档改动检查链接、路径与命令的准确性。

```sh
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

开发包位于 `app/build/outputs/apk/debug/app-debug.apk`。给 Pad 交付可覆盖安装的包时，使用 `scripts/sign-test-apk.sh` 生成 `external-vnc-test.apk`，并核对包名与签名。分发流程与密钥配置见 [README](README.md#测试包与覆盖安装)。

- 回归测试关注可观察结果。协议测试优先用本地服务端替身和有超时的同步，覆盖实际报文、状态转换及失败路径。只有关键行为缺少覆盖时才补测，避免为测试引入额外的生产抽象。
- 涉及呈现或输入时，验证所改动的本地输出、缩放坐标、失焦和断开行为。HDMI 热插拔、实体键鼠、无障碍快捷键与 macOS 屏幕共享兼容性需要对应的 Pad、外设或 Mac 实测。
- 交付时写明执行的命令、通过或失败的结果，以及仍待验证的场景。协议替身的结果和实机结果分别记录。

## 文档、提交与开源来源

- 用户操作、配置流程或兼容性发生变化时，同步 [README](README.md) 的使用说明和限制。复现报告记录设备、系统版本、步骤、预期与实际结果，并检查诊断日志是否已脱敏。
- 提交延续 `feat:`、`fix:`、`test:`、`docs:` 等前缀。PR 说明改动动机、用户影响和验证结果，界面改动按需附截图。每个 PR 尽量围绕一个能独立评审的问题。
- 项目使用 [MIT 许可证](LICENSE)。参考上游时注明项目和依据。引入代码、资源或依赖前核查许可证、兼容性与分发义务，并保留所需的版权与许可声明。

### 参考项目

- VNC 会话、画面和输入职责划分。 [AVNC](https://github.com/gujjwal00/avnc/blob/1e209d630d106d1901f6d8bec671da6c41c2f18a/app/src/main/java/com/gaurav/avnc/Architecture.kt)
- JVM、集成和设备测试分层。 [Android Architecture Samples](https://github.com/android/architecture-samples#android-architecture-samples)
- 可复现的问题报告与聚焦改动的评审。 [AndroidX Media](https://github.com/androidx/media/blob/release/CONTRIBUTING.md) · [Signal Android](https://github.com/signalapp/Signal-Android/blob/main/CONTRIBUTING.md)
