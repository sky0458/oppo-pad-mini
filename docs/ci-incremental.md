# Android CI 增量续跑（v0.19.4 开发分支）

- 同一 SHA 的 runner/网络瞬态故障可重跑失败 job；修复源码后必须推送新提交，不对旧 SHA 重跑。
- 可信仓库的 v0.19.4 分支 push/dispatch 才允许复用。PR、main、手工 full_rebuild=true 执行全量。每周重新采样，runner image、CPU、kernel、实际 JDK/Rust/C 编译器及相关环境变化时失效。缓存缺失或报告校验失败则执行，失败绝不保存；没有 restore-keys。
- 检查点以阶段命令、精确 Git 输入树、工具链指纹、报告约定、阶段实现和周次为键。成功立即保存，即使后续步骤失败。只缓存日志、CSV 和 PASS 凭证（SHA-256）；不缓存 APK、签名、可执行文件，也不重写 CSV 原始提交号。报告明确列出原始 run/SHA 和本次 SHA。
- Native ownership/direct release 仅依赖 Native 树和各自脚本；差分/QEMU 依赖 Native 与 Java codec；JNI preflight/benchmark 依赖 Native 与真实 transport；JVM loopback 依赖 common/repo/domain/service 和 harness，不依赖 Android UI 或 Rust。Zlib 对比仅依赖 codec 及相关 Java 文件。新增依赖必须同步扩大相应路径。
- 0190/0192/0193 的 4K release 门禁分别缓存；仍分别校验三个场景、每组五对，失败不允许签名。Native direct 的全部 84 项指标仍一次完整执行，不调整阈值、噪声规则或基准。性能结果只在同源码/同环境类别内复用，不表示当前 runner 新测量。
- Android qualityGate、Debug/diagnostic/Release APK 和 provenance 校验仍在每个新提交执行，开发分支允许 Gradle 原生任务级 build-cache。APK 必须包含当前 GITHUB_SHA，固定证书与发布授权不变。原有依赖和串行基准次序保留，避免并行争抢 CPU 引入基准噪声。
- 首轮需填充新检查点，后续才有命中；同一阶段失败即重跑该阶段全部命令。缓存是可丢失优化，平台清理、环境漂移或不确定依赖时宁可多跑。测试报告中的 REUSED 与 RUN/PASS/FAIL 为验收依据。主分支全量不依赖开发缓存。

预检命令通过独立 bash -e -o pipefail 子进程执行，避免管道左侧的命令组掩盖中间失败。开发分支允许 setup-gradle 写入本分支 Gradle 缓存；原本默认只读不能可靠积累增量编译结果。Native JNI 扩展 CSV 在启用扩展报告时必须全部非空。集成测试使用临时 Git 仓库验证成功后无关提交复用、依赖变更强制重跑、失败不生成 PASS 凭证。
