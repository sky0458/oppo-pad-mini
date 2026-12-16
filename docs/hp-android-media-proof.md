# 本地 Android 视频解码诊断

安装 CI 产物 `external-vnc-resolution-diagnostic` 中的 APK（包名 `io.github.externalvnc.diagnostic`），从系统桌面打开「本地视频解码诊断」，点「运行本地解码」。不用填写地址、登录或开启网络。结果页显示本 APK 的 SHA、Android 版本、解码器名称、是否验证成功，可复制后回传。它与日常 VNC/RDP APK 的包名不同，不会覆盖日常版本。CI 使用 debug 签名；早先另一个签名的 `.diagnostic` 包不能用它覆盖，不要卸载日常版本。

## 实际设备验收

试验先从 AVC 内置视频真实解出编号 1、2，排尽旧解码器输出，主动省略依赖单元 3、4，释放旧实例并用相同已验证的配置重新创建。新实例先拒绝旧代次的输入和取出，再从编号 5 的独立起点提交，核对返回画面的 5、6、7、8。每帧都要同时通过 64×64 裁切区尺寸、时间戳、顺序和真实 Y 平面四象限标记；只通过提交次数不能成功。设备不提供可读 YUV 输出时报错，不估算成功。每段循环有截止时间；系统编解码器调用在工作线程，退出取消当前报告，资源由该线程释放。

这验证的是局部 Android 解码和重建，不进行 Surface 或 HDMI 画面实验，不测屏幕显示帧率，也不连接任何远端。原有 [纯 Java 交接](hp-video-decode-handoff.md) 与本 Android 适配器仍是分开核验的两条路径。Apple High Performance 协议、线上认证、时序、实际播放和性能不在本包。GitHub Actions 只编译并核验包名、同 SHA、fixture 内容及 debug 签名；**真正的 MediaCodec 结果要从 Pad 上跑完回传**。

## 自生成素材可复核记录

- 1690 字节，SHA-256 `975b2320f695737b9346757bf9768751f1cbe768e959fe2515546c5ee94cfa42`。仅 `resolutionDiagnostic` 含素材和启动项。64×64、8 fps、8 帧，AVC Constrained Baseline，level 3.0，两个闭合 GOP，无 B 帧；独立起点是 #1 和 #5。PTS 从 0 开始，间隔 125000 微秒。
- 隔离云端自行生成，FFmpeg 7.1.6-0+deb13u1，x264 core 164 r3108。在该主机上核对了 8 帧标记及 PTS、同步点；这没有测试 Android。生成工具未作为 Android 依赖或随 APK 打包，素材不含任何外部画面。编码器写入自身常规标识元数据。
- 原始值为 8 个自行绘制的 YUV420p 画面。左上、右上、左下、右下象限按编号第 0 到第 3 位填入 Y=32/220，U/V=128。可用以下命令复造原材料和编码。

```sh
python3 - <<'PY' | ffmpeg -v error -y -f rawvideo -pixel_format yuv420p -video_size 64x64 -framerate 8 -i pipe:0 -an -c:v libx264 -profile:v baseline -level:v 3.0 -pix_fmt yuv420p -threads 1 -x264-params keyint=4:min-keyint=4:scenecut=0:open-gop=0:bframes=0 -video_track_timescale 1000000 -f mp4 hp_codec_proof.mp4
import sys
for n in range(1, 9):
    y = bytes(220 if n & (1 << ((col >= 32) + 2 * (row >= 32))) else 32
              for row in range(64) for col in range(64))
    sys.stdout.buffer.write(y + bytes([128]) * 2048)
PY
```

API 依据：[Android MediaExtractor](https://developer.android.com/reference/android/media/MediaExtractor)、[MediaCodec](https://developer.android.com/reference/android/media/MediaCodec)、[Image.Plane](https://developer.android.com/reference/android/media/Image.Plane)。仅在 Android 自带编解码器上使用这些标准接口。
