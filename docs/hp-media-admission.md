# 高性能屏幕共享研究：单次登录准入（QA-T01）

**这不是 Apple 协议实现。** 当前只有本地安全策略和合成验证。没有新增协议选项、真实连接适配器、媒体通道、降级路径或发布开关。登录成功只表示合成对端接受了测试请求，不能据此开放媒体或向用户宣称已连接。

## 设计边界

- 登录准入规则位于包内 [MediaAdmission](../app/src/main/java/io/github/externalvnc/repo/manager/hp/MediaAdmission.java)。先检查逻辑会话、传输代次和独立登记的公钥摘要快照，再允许适配器打开控制连接。只接受与登记身份一致、对本通道和本会话完成持钥校验且有获准登录方式的对端。公钥摘要选用 SHA-256(X.509 SubjectPublicKeyInfo)，是本地策略，既不是 RDP 证书摘要，也不是 Apple 线上字段。
- 单次尝试在进入回调前即被取走。取消可撤销尚未授予的登录许可；不能撤回已发出的请求。成功、拒绝、异常均关闭通道，不自动重试。这里没有生产层网络取消、重连、凭据存储或媒体协商。
- 原有 VNC/RDP 仍由 `DesktopConnections` 显式分派，且没有默认分支。若新增协议类型，必须显式处理才能通过编译；不会自动进入 VNC，RDP 不可用时仍在打开连接前报告原错误。这个限制不注册 Apple HP 后端。新增的 [ArchUnit 规则](../app/src/test/java/io/github/externalvnc/ArchitectureRulesTest.java) 禁止主源码接入该包，也限制包内直接依赖网络接口和现有两种后端。

## 可复核的测试约定

| 路径 | 观测和断言 |
| --- | --- |
| [回环 TLS](../app/src/test/java/io/github/externalvnc/repo/manager/hp/MediaAdmissionTlsTest.java) | 从 `RemoteSession.start` 进入，注入仅限测试的工厂，不加载真实配置。每例独立回环端口和 TLS 1.3 上下文。服务端统计实际连接、假登录、过早登录及其他请求，等待流结束及工作线程退出。额外工厂调用、切换认证、意外传输操作均失败。不是 UI、正式协议分派或物理设备测试。 |
| [临时证书](../app/src/test/java/io/github/externalvnc/repo/manager/hp/LoopbackCertificates.java) | 在 CI 临时目录生成同一测试 CA、相同 IP 身份的不同叶证书。夹具显式使用 CI 的 Temurin 17 自带 SunJSSE 及 PKIX，不依赖其他测试可能改变的全局 provider 顺序。客户端只信任此 CA 并核对 IP。匹配和换身份都必须完成 TLS 握手，换身份仅因预登记公钥不同被拒。测试密钥不进仓库、包或日志。 |
| 六个回环用例 | 匹配：登录 1 次；缺 pin：控制连接 0 次；换身份、仅提供其他方式、证明前取消后迟到成功：均登录 0 次；明确拒绝：登录恰好 1 次。没有媒体开启接口，不把它说成真实 UDP 抓包结果。 |
| [独立 JCA 验证器](../app/src/test/java/io/github/externalvnc/repo/manager/hp/MediaAdmissionTest.java) | 复制公开身份但无私钥的负例由独立签名验证覆盖：空证明、错误私钥、旧代次、其他通道随机挑战均失败。另测重入、登录回包丢失和登记数组被修改。此处未伪造 TLS 握手，挑战和签名仅为测试数据。 |

通过现有 Android CI 的 `android-quality` 任务（含 `:app:qualityGate`）核验上述断言。六例 TLS 回环由 `:app:testHpTlsLoopback` 在独立 JVM 执行，防止 Robolectric 改变全局加密提供方后影响 JSSE 内部调用。运行 `:app:testDebugUnitTest` 也会执行该任务。回环报告在 `app/build/test-results/testHpTlsLoopback/`，随 CI 证据上传；原 JVM 报告、静态检查和覆盖率门禁全部保留。本说明记录的是预期，不是执行结果。Apple 的握手、身份来源、媒体协商、路由和设备性能仍未知。

## 来源记录（2026-12-15 UTC）

- 项目自身 MIT 基线 `75f2c1a84cd6c357af5a96822a4efd7295145835`：`AGENTS.md`、`RemoteSession` / `RemoteConnection`、`OperationIdentity.SessionIdentity`、`SessionService` / `SessionTransportEvents`、`DesktopConnections`、原有 VNC/RDP 生命周期与 JVM 测试入口。新增实现和夹具均在该基线上独立编写，无新增依赖。
- 仅行为输入：经审核的 v0.1 规格 `behavior-spec.md`，SHA-256 `0ef56d5f60c42c22256bb7dfca28560cde0d0f61d07b3d5505e954e6ce5b9918`；QA-T01 rev.1 `qa-t01-fixture.json`，SHA-256 `045920160176296e79f0d766a01802c4fee000cff7dbe41e0afebc4abd952810`。原始材料另存，不引入实现、私有报文或外部样本。
- [Apple 用户指南](https://support.apple.com/en-ie/guide/mac-help/mchl1883115d/27/mac/27)：仅确认产品模式，不用于推断协议。[RFC 8446 §4.4.3](https://www.rfc-editor.org/rfc/rfc8446.html#section-4.4.3) 和 [RFC 9525](https://www.rfc-editor.org/rfc/rfc9525.html)：仅说明 TLS 夹具的持钥及服务身份验证。[RFC 7301 §3](https://www.rfc-editor.org/rfc/rfc7301.html#section-3)：合成测试的两种登录方式通过当前 TLS 握手选择，名称自行定义，与 Apple 协议无关。证书产生依据 [JDK 17 keytool](https://docs.oracle.com/en/java/javase/17/docs/specs/man/keytool.html)，进程输出使用 [Android SDK 兼容的文件重定向](https://developer.android.com/reference/java/lang/ProcessBuilder#redirectOutput(java.io.File))。
- Android 官方 API：[Key](https://developer.android.com/reference/java/security/Key)、[MessageDigest](https://developer.android.com/reference/java/security/MessageDigest)、[AtomicReference](https://developer.android.com/reference/java/util/concurrent/atomic/AtomicReference)、[AtomicBoolean](https://developer.android.com/reference/java/util/concurrent/atomic/AtomicBoolean)。夹具：[SSLSocket](https://developer.android.com/reference/javax/net/ssl/SSLSocket)、[SSLSession](https://developer.android.com/reference/javax/net/ssl/SSLSession)、[SSLParameters](https://developer.android.com/reference/javax/net/ssl/SSLParameters)、[Signature](https://developer.android.com/reference/java/security/Signature)、[KeyPairGenerator](https://developer.android.com/reference/java/security/KeyPairGenerator)、[ECGenParameterSpec](https://developer.android.com/reference/java/security/spec/ECGenParameterSpec)、[SecureRandom](https://developer.android.com/reference/java/security/SecureRandom)。
