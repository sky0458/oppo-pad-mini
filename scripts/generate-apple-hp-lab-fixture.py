#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Generate the offline lab's two 720p AVC marker GOPs; no input files."""
import subprocess
import sys


def main():
    dest = sys.argv[1] if len(sys.argv) > 1 else (
        "app/src/appleHpLab/res/raw/hp_offline_720p_v2.mp4"
    )
    width, height, fps = 1280, 720, 30
    args = [
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
        "-f", "rawvideo", "-pixel_format", "yuv420p", "-video_size", "1280x720",
        "-framerate", str(fps), "-i", "pipe:0", "-an", "-c:v", "libx264",
        "-pix_fmt", "yuv420p", "-profile:v", "baseline", "-level:v", "3.1",
        "-threads", "1", "-x264-params", "keyint=12:min-keyint=12:scenecut=0:bframes=0:open-gop=0",
        "-color_range", "tv", "-color_primaries", "bt709", "-color_trc", "bt709",
        "-colorspace", "bt709", "-video_track_timescale", "1000000", dest,
    ]
    with subprocess.Popen(args, stdin=subprocess.PIPE) as encoder:
        assert encoder.stdin is not None
        for sample in range(24):
            # The high bit cannot match across the two generations.
            marker = 1 + sample % 7 if sample < 12 else 9 + (sample - 12) % 7
            left = width // 2
            top = height // 2
            for row in range(2):
                high = lambda quadrant: 220 if marker & (1 << quadrant) else 32
                row_y = bytes([high(row * 2)]) * left + bytes([high(row * 2 + 1)]) * left
                encoder.stdin.write(row_y * top)
            encoder.stdin.write(bytes([128]) * (width * height // 2))
        encoder.stdin.close()
        status = encoder.wait()
        if status:
            raise SystemExit(status)


if __name__ == "__main__":
    main()
