# 压缩视频单元交接、背压与重置

[VideoDecodeHandoff](../app/src/main/java/io/github/externalvnc/repo/manager/hp/VideoDecodeHandoff.java) 是 [有界队列](hp-access-unit-queue.md) 的包内同步消费端。同一条活跃链使用同一个交接对象和解码器，不交替接管。每次最多处理一个单元，不开线程、计时器或等待循环。没有连接适配器、真实解码器或输出接入。

- 只在解码器确认接收后移除队首。明确未提交的 `WOULD_BLOCK` 保留原单元、序号和初始驻留时间，不复制载荷，也不重置已配置的同一依赖链。由未来的后台媒体所有者在解码器有输入条件时重试，不在 UI 线程轮询，也不把 `WOULD_BLOCK` 当作缺帧。
- 作用域包含会话、媒体代次及队列内的依赖链身份。同一媒体代次换链也必须重新配置。未来 Android 适配器要为每次配置分配更新的解码器实例代次，不能用媒体代次代替它；入队序号也不是显示时间戳。
- 重置和提交回调返回后重核是否仍是**同一队首**且未过期。超载、过期、断代或真正的拒绝会使依赖链失效，必须等可信起点。结果不明的异常原样传播并仅废弃对应旧链。已提交的输入不能撤回，过期或失效的返回不算当前链成功，之后仍须隔离旧解码输出。
- 队列只有一个同步借用，即使多个交接对象引用它也不能越过队首。同步视图不得在返回后保留；旧头若在回调内被淘汰，仍计入条数和字节预算直到释放。队列和同步借用的合计受原上限约束，不是传输组包和解码器的总内存上限。

## 验证与来源

[交接测试](../app/src/test/java/io/github/externalvnc/repo/manager/hp/VideoDecodeHandoffTest.java) 延续自生成编号载荷和记录型解码替身，覆盖两类短暂背压（起点及依赖单元）、原始期限、已失效的提交、重入及错误传播。[队列测试](../app/src/test/java/io/github/externalvnc/repo/manager/hp/VideoAccessQueueTest.java) 检查旧借用撤销后仍占用上限。它们不解析视频或产生像素。

[Android MediaCodec API](https://developer.android.com/reference/android/media/MediaCodec#dequeueInputBuffer(long)) 定义无可用输入缓冲时返回 `-1`。本项目原有 `AndroidVideoDecoder` 把它报告为 `WOULD_BLOCK`；[独立 AVC 诊断](hp-android-media-proof.md) 已仅在输入接受后推进，不改该入口，也不将其与这里的队列拼接。CI 只验证纯 Java 契约和 Android 构建，不验证真实 codec 在此交接路径上的运行，亦不证明 Apple 协议、可见画面、Pad 或 HDMI 性能。
