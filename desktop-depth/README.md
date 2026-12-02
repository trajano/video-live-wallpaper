# Desktop wallpaper depth

The preprocessor estimates relative inverse depth and embeds it as a separate
video track in an MP4. It copies the input video's primary picture and audio
streams. For a still image, it creates a single-frame H.264 colour track so the
result can use the same MP4 format. The input image remains a separate file.
The Android app can play depth-enhanced files in the system wallpaper preview
and as a live wallpaper. See [Try depth parallax](../README.md#try-depth-parallax).

## Setup on Windows

Use Python 3.12, Git Bash, an NVIDIA driver compatible with the installed
PyTorch CUDA build, and an FFmpeg build with `ffprobe` and the chosen encoder.
Run these commands from the repository root:

```bash
python -m venv desktop-depth/.venv
source desktop-depth/.venv/Scripts/activate
python -m pip install torch torchvision --index-url https://download.pytorch.org/whl/cu128
python -m pip install "av>=19" numpy opencv-python tqdm einops easydict pillow huggingface-hub
git clone https://github.com/DepthAnything/Video-Depth-Anything desktop-depth/.model
git -C desktop-depth/.model checkout --detach 4f5ae23172ba60fd7bc11ef671cca678842c7072
```

The tool downloads the selected checkpoint on first use. For offline runs,
pass a local checkpoint with `--checkpoint`. Use `--device cpu --precision
fp32` for a CPU run and select a software encoder if NVENC is unavailable.
Consult the upstream checkpoint license before using or redistributing weights.
[Video Depth Anything checkpoints](https://github.com/DepthAnything/Video-Depth-Anything#pre-trained-models)

## Usage

```bash
python desktop-depth/wallpaper_depth.py input.mp4 -o output.depth.mp4
python desktop-depth/wallpaper_depth.py photo.jpg -o photo.depth.mp4 --image-duration 5
python desktop-depth/wallpaper_depth.py input.mp4 -o compatible.depth.mp4 \
  --depth-codec h264 --depth-size 360x640 --depth-fps 15
python desktop-depth/wallpaper_depth.py --help
```

The initial settings are Small, FP16 on CUDA device 0, nominal inference size
280, quarter-resolution depth, source timestamps, and HEVC Main10 via NVENC.
Inference size adjusts to the source aspect ratio and the network's patch
size. `--depth-fps` caps the depth sampling rate by selecting source frames at
or after each sample boundary. Use `--depth-codec hevc-software` for x265 or
`--depth-codec av1` for SVT-AV1. `--depth-bit-depth 8` is available for either
codec and is the H.264 default. Encoder quality values are encoder-specific.
NVENC enforces a minimum raster size. On the tested RTX 3060, 72×128 was
rejected and 144×256 worked. Use x265 for very small depth tracks.

The tool uses 32-frame temporal windows with eight shared frames. It fits
scale and offset on the overlap and blends those frames. An image-difference
heuristic resets window history on suspected cuts. Fast motion and transitions
can affect that heuristic. Normalization runs across the whole asset and can
compress contrast when outliers or very different scenes share the asset.
Temporary storage grows with clip length and depth resolution. Ctrl+C
cancels processing and the output is published after encoding succeeds.
Use an output directory on a filesystem that supports hard links, such as
NTFS, for atomic publishing without `--overwrite`.

Still input is identified by extension and uses the first decoded image.
Odd-sized images are padded on the right or bottom before colour encoding.
Video codecs and source audio must be compatible with MP4 stream copy.
The output carries the first playable video and all compatible audio tracks.
Subtitles and other auxiliary tracks are outside the initial utility.

## MP4 depth format v1

The colour video has track ID 1 and is the default. Depth has track ID 2 and
the exact MP4 track handler name `wallpaper-depth-v1`. The file-level
`wallpaper_depth` metadata tag contains JSON with the version, track IDs,
representation, normalization, encoding parameters, alignment, and model
diagnostics. The Android app validates the versioned video handler and track
IDs from the MP4 headers before using `MediaFormat.KEY_TRACK_ID` to select
decoder inputs. The Android v1 renderer uses the fixed v1 luma and alignment
conventions. [MediaFormat reference](https://developer.android.com/reference/android/media/MediaFormat#KEY_TRACK_ID),
[AOSP MP4 extractor](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/module/extractors/mp4/MPEG4Extractor.cpp)

Depth is relative inverse depth. Zero is far, one is near. Intermediate
values are linearly normalized from asset-wide aligned prediction extrema.
Constant predictions map to 0.5. Luma uses limited range (16 to 235 at 8-bit,
64 to 940 at 10-bit). Chroma is neutral. BT.709 signaling describes the
encoded video. A depth consumer should recover normalized luma without
applying a display transfer curve or tone mapping. Clamp the normalized result
to 0–1 to handle overshoot from lossy compression.

Depth coordinates span the decoded colour raster before its display rotation
and sample aspect ratio are applied. Apply the colour track's display transform
to both. The depth track uses square pixels and has no additional padding or
crop relative to the colour raster. Depth timestamps use a microsecond clock
and correspond to colour presentation timestamps. With reduced depth rate,
hold the last available depth sample until the next depth timestamp.

## Verification

```bash
python -m unittest discover -s desktop-depth -v
ffprobe -v error -show_format -show_streams output.depth.mp4
ffprobe -v error -select_streams v:0 -show_packets -show_data_hash sha256 input.mp4
ffprobe -v error -select_streams v:0 -show_packets -show_data_hash sha256 output.depth.mp4
```

Compare the colour packet hashes and presentation timestamps in sequence.
The automated tests generate their own portrait VFR video and still image,
and use a deterministic estimator to exercise timing and packaging.

For GPU benchmarks, run Small, Base, and Large in separate processes on
the same local clips with identical inference size, precision, depth raster,
codec, and quality. Retain the JSON output and record the driver and
checkpoint revision. Peak CUDA allocation in the tool is a PyTorch allocator
measurement. Record process-level GPU memory separately when available.
Review the depth in motion around fine edges, cuts, and loop boundaries.
Use equivalent settings for 8-bit and 10-bit captures.

See [the RTX 3060 smoke benchmark](BENCHMARK.md) for the sample recipe and
measured preprocessing results.

Base and Large share the Small adapter. RollingDepth and DepthCrafter remain
candidates for later evaluation. Loop-specific alignment, Android dual-decoder
support, GPU depth precision and battery comparisons require separate
validation. [RollingDepth](https://github.com/prs-eth/RollingDepth), [DepthCrafter](https://github.com/Tencent/DepthCrafter)
