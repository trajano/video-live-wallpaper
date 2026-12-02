# RTX 3060 desktop smoke benchmark

The sample is a 70-frame, 288×512 portrait crop of the roller-coaster clip
in the pinned Video Depth Anything checkout. It exercises moving subjects,
fine rails and several temporal inference windows. It covers one scene and
one camera angle. [Upstream example footage](https://github.com/DepthAnything/Video-Depth-Anything/tree/4f5ae23172ba60fd7bc11ef671cca678842c7072/assets/example_videos)

## Reproduce

Use the setup in [the desktop guide](README.md). The tested GPU was a
12,288 MiB NVIDIA GeForce RTX 3060 with driver 610.88, PyTorch 2.11.0+cu128,
PyAV 19.0.2, and FFmpeg 9.0.2 on Windows build 26300.

```bash
mkdir -p desktop-depth/.cache
ffmpeg -i desktop-depth/.model/assets/example_videos/davis_rollercoaster.mp4 \
  -t 3 -vf "crop='trunc(ih*9/32)*2':ih,scale=288:512,fps=24" \
  -an -c:v libx264 -crf 17 desktop-depth/.cache/portrait-source.mp4
for model in small base large; do
  python desktop-depth/wallpaper_depth.py desktop-depth/.cache/portrait-source.mp4 \
    -o "desktop-depth/.cache/portrait-$model-main10.depth.mp4" \
    --model "$model" --depth-size 144x256
done
```

Use `--depth-codec hevc --depth-bit-depth 8`, `--depth-codec h264`, or
`--depth-codec av1` with Small for the alternate encodings. Use separate
outputs. The runs used FP16, nominal inference size 280, 144×256 depth,
one sample per colour frame, and encoder quality 16. The quality number
has different meanings across encoders.

## Results

Inference time includes input decoding, temporal alignment and the depth
spool. Encoding includes conversion to the intermediate, final depth
encoding and muxing. Total excludes model loading and checkpoint download.
Peak memory is the amount PyTorch allocated on CUDA. These are single-run
measurements.

| Model | Depth codec | Inference fps | Peak CUDA MiB | Encode and mux (s) | Total (s) | MP4 bytes |
|---|---|---:|---:|---:|---:|---:|
| Small | HEVC Main10 NVENC | 28.52 | 1,015.3 | 0.548 | 3.003 | 798,466 |
| Small | HEVC 8-bit NVENC | 26.83 | 1,015.3 | 0.516 | 3.124 | 784,307 |
| Small | H.264 8-bit | 25.57 | 1,015.3 | 0.364 | 3.101 | 725,449 |
| Small | AV1 10-bit | 13.54 | 1,015.3 | 2.177 | 7.346 | 796,368 |
| Base | HEVC Main10 NVENC | 13.04 | 2,184.2 | 0.832 | 6.201 | 802,622 |
| Large | HEVC Main10 NVENC | 8.86 | 3,967.4 | 0.457 | 8.358 | 810,318 |

Checkpoint SHA-256 values:

- Small `13379300b739e659f076a59d52e9801bd8d38c541a7e71f73bbca4dcfb013609`
- Base `775e578e8f9431ec0496514aa466bd0a1f67c28d0f518267809f35a43c04329b`
- Large `43df27c6b396042ba34ff7b798ab279f64d204d2e86d7a373968f8fa36d0e6fa`

FFprobe reported 70 frames and a duration of 2.916667 seconds for both
tracks in the Small Main10 sample. For all six video outputs, all 70
colour packets had identical SHA-256 payload hashes, PTS and DTS, and
the depth PTS matched the colour PTS. The first software-decoded Main10
sample contained 443 distinct luma codes and neutral chroma. The colour
and depth preview at one second shows the rails and riders separated from
the sky. The still-image run produced two single-frame video tracks, each
lasting two seconds.

Depth quality rankings, codec quality parity, Android texture precision and
battery use remain unmeasured. Small remains the baseline pending quality
comparisons across a wider set of clips.
