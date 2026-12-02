"""Extract temporal inverse depth and embed it in a wallpaper MP4."""

import argparse
from fractions import Fraction
from itertools import chain
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time

from model import MODELS, VideoDepthAnything
from temporal import aligned_depth

import av
import numpy as np


CLOCK = Fraction(1, 1_000_000)
TRACK_MARKER = "wallpaper-depth-v1"
STILLS = {".jpg", ".jpeg", ".png", ".webp", ".bmp", ".tif", ".tiff", ".avif", ".heic"}
ENCODERS = {
    "hevc": ("hevc_nvenc", "-cq"),
    "hevc-software": ("libx265", "-crf"),
    "av1": ("libsvtav1", "-crf"),
    "h264": ("libx264", "-crf"),
}


def ffmpeg(*arguments):
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin",
                    "-y", *map(str, arguments)], check=True)


def video_stream(container):
    return next((stream for stream in container.streams.video
                 if not stream.disposition & av.stream.Disposition.attached_pic), None)


def read_frames(container, stream, model_size):
    width, height = stream.width, stream.height
    sar = stream.sample_aspect_ratio or 1
    display_width = width * float(sar)
    scale = min(1, model_size * 2 / max(display_width, height))
    size = (max(2, round(display_width * scale)), max(2, round(height * scale)))
    previous_pts = None
    for frame in container.decode(stream):
        if frame.pts is None:
            raise ValueError("Source frame is missing its presentation timestamp.")
        pts = round(frame.pts * frame.time_base / CLOCK)
        if previous_pts is not None and pts <= previous_pts:
            raise ValueError("Source presentation timestamps must increase in display order.")
        previous_pts = pts
        duration = round((frame.duration or 0) * frame.time_base / CLOCK)
        rgb = frame.to_ndarray(width=size[0], height=size[1], format="rgb24")
        yield pts, duration, rgb, frame.rotation


def spool_depth(source, spool, model, options):
    minimum, maximum = float("inf"), float("-inf")
    count = 0
    with av.open(str(source)) as container, spool.open("wb") as values, spool.with_suffix(".jsonl").open("w") as timing:
        stream = video_stream(container)
        if stream is None:
            raise ValueError("Input has no playable video track.")
        if any(s.metadata.get("handler_name") == TRACK_MARKER for s in container.streams.video):
            raise ValueError("Input already contains a wallpaper depth track. Use the original source.")
        width = max(2, round(stream.width * options.depth_scale / 2) * 2)
        height = max(2, round(stream.height * options.depth_scale / 2) * 2)
        if options.depth_size:
            width, height = options.depth_size
        rate = stream.average_rate or Fraction(30)
        fallback_duration = round(1 / rate / CLOCK)
        decoded = read_frames(container, stream, options.inference_size)
        first = next(decoded, None)
        if first is None:
            raise ValueError("Input has no decodable video frames.")
        rotation = first[3]
        turns = (rotation // 90) % 4 if rotation % 90 == 0 else 0
        frames = ((pts, duration, np.rot90(rgb, turns))
                  for pts, duration, rgb, _ in chain((first,), decoded))
        model_raster = (width, height) if turns % 2 else (height, width)
        next_sample = None
        period = 1 / Fraction(str(options.depth_fps)) / CLOCK if options.depth_fps else None
        last_written = None
        for pts, duration, depth in aligned_depth(frames, model, model_raster, options.scene_cut):
            if count == 0:
                start_pts = next_sample = pts
            count += 1
            if count == 1 or count % 24 == 0:
                print(f"Inferred {count} frames", file=sys.stderr, flush=True)
            minimum = min(minimum, float(depth.min()))
            maximum = max(maximum, float(depth.max()))
            if period is None or pts >= next_sample:
                values.write(np.rot90(depth, -turns).astype("<f4", copy=False).tobytes())
                timing.write(json.dumps(pts - start_pts) + "\n")
                last_written = pts
                if period is not None:
                    next_sample += (int((pts - next_sample) // period) + 1) * period
        end = pts + (duration or fallback_duration)
        return stream.index, width, height, minimum, maximum, start_pts, end - last_written, count


def depth_intermediate(spool, path, width, height, minimum, maximum):
    with av.open(str(path), "w", format="nut") as output, spool.open("rb") as values, spool.with_suffix(".jsonl").open() as timing:
        stream = output.add_stream("ffv1", rate=30)
        stream.width = width
        stream.height = height
        stream.pix_fmt = "gray16le"
        stream.codec_context.time_base = CLOCK
        stream.time_base = CLOCK
        count = 0
        for line in timing:
            depth = np.fromfile(values, dtype="<f4", count=width * height).reshape(height, width)
            span = maximum - minimum
            normalized = (depth - minimum) / span if span > 0 else np.full_like(depth, 0.5)
            luma = np.rint(np.clip(normalized, 0, 1) * 65535).astype("<u2")
            frame = av.VideoFrame.from_ndarray(luma, format="gray16le")
            frame.pts = json.loads(line)
            frame.time_base = CLOCK
            output.mux(stream.encode(frame))
            count += 1
        output.mux(stream.encode(None))
    return count


def mux_depth(source, depth, output, source_index, count, start_pts, last_duration, options):
    encoder, quality_option = ENCODERS[options.depth_codec]
    pixel_format = "yuv420p10le" if options.depth_bit_depth == 10 else "yuv420p"
    neutral = 1 << (options.depth_bit_depth - 1)
    metadata = json.dumps({
        "version": 1, "depth_track_id": 2, "colour_track_id": 1,
        "representation": "relative-inverse", "near": 1, "far": 0,
        "normalization": "asset-min-max", "bit_depth": options.depth_bit_depth,
        "range": "limited", "matrix": "bt709", "primaries": "bt709", "transfer": "bt709",
        "alignment": "colour-coded-raster", "crop": [0, 0, 0, 0], "padding": [0, 0, 0, 0],
        "model": f"video-depth-anything-{options.model}",
    }, separators=(",", ":"))
    flags = ["-tag:v:1", "hvc1"] if options.depth_codec.startswith("hevc") else []
    if options.depth_codec == "hevc":
        flags += ["-rc:v:1", "vbr", "-b:v:1", "0"]
    ffmpeg(
        "-copyts", "-i", source, "-itsoffset", f"{start_pts}us", "-i", depth,
        "-map", f"0:{source_index}", "-map", "1:v:0", "-map", "0:a?", "-map_metadata", "0",
        "-c", "copy", "-c:v:1", encoder, quality_option + ":v:1", options.quality,
        "-filter:v:1", f"scale=in_range=full:out_range=limited,format={pixel_format},"
        f"lutyuv=u={neutral}:v={neutral},setsar=1",
        "-color_range:v:1", "tv", "-colorspace:v:1", "bt709", "-color_primaries:v:1", "bt709",
        "-color_trc:v:1", "bt709", "-bf:v:1", "0", "-fps_mode:v:1", "passthrough",
        "-enc_time_base:v:1", "1:1000000", "-bsf:v:1",
        rf"setts=duration=if(eq(N\,{count - 1})\,{last_duration}/(1000000*TB)\,DURATION)",
        "-streamid", "0:1", "-streamid", "1:2", "-use_stream_ids_as_track_ids", "1",
        "-metadata:s:v:1", f"handler_name={TRACK_MARKER}", "-metadata", f"wallpaper_depth={metadata}",
        "-disposition:v:0", "default", "-disposition:v:1", "0", "-avoid_negative_ts", "disabled",
        "-movie_timescale", "1000000", "-movflags", "+faststart+use_metadata_tags", *flags, output,
    )


def process(options, model):
    source, output = options.input.resolve(), options.output.resolve()
    if source == output:
        raise ValueError("Input and output must be different files.")
    if output.exists() and (not options.overwrite or source.samefile(output)):
        raise ValueError("Output already exists. Use --overwrite for a separate output file.")
    if output.suffix.lower() != ".mp4":
        raise ValueError("The output must have an .mp4 extension.")
    if not source.is_file():
        raise ValueError(f"Input file does not exist: {source}")
    start = time.perf_counter()
    with tempfile.TemporaryDirectory(prefix="wallpaper-depth-", dir=output.parent) as temporary:
        work = Path(temporary)
        if source.suffix.lower() in STILLS:
            still = work / "still.mp4"
            ffmpeg("-i", source, "-map", "0:v:0", "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2",
                   "-frames:v", "1", "-r", str(1 / Fraction(str(options.image_duration))),
                   "-c:v", "libx264", "-crf", "12", "-pix_fmt", "yuv420p", still)
            source = still
        spool = work / "depth.f32"
        index, width, height, minimum, maximum, start_pts, duration, frame_count = spool_depth(
            source, spool, model, options
        )
        inferred = time.perf_counter()
        intermediate = work / "depth.nut"
        count = depth_intermediate(spool, intermediate, width, height, minimum, maximum)
        staged = work / "output.mp4"
        print(f"Encoding {count} depth frames at {width}x{height}", file=sys.stderr, flush=True)
        mux_depth(source, intermediate, staged, index, count, start_pts, duration, options)
        if options.overwrite:
            staged.replace(output)
        else:
            # Publishing a hard link fails atomically if another process created the destination.
            output.hardlink_to(staged)
    end = time.perf_counter()
    peak = model.peak_vram()
    print(json.dumps({
        "output": str(output), "source_frames": frame_count, "depth_frames": count,
        "inference_seconds": round(inferred - start, 3),
        "inference_fps": round(frame_count / (inferred - start), 2),
        "encode_and_mux_seconds": round(end - inferred, 3),
        "total_seconds": round(end - start, 3),
        "peak_cuda_allocated_mib": round(peak / 2**20, 1) if peak is not None else None,
        "output_bytes": output.stat().st_size,
    }))


def raster(value):
    try:
        width, height = map(int, value.lower().split("x"))
        if width < 2 or height < 2 or width % 2 or height % 2:
            raise ValueError
        return width, height
    except ValueError as error:
        raise argparse.ArgumentTypeError("use even dimensions such as 360x640") from error


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("-o", "--output", required=True, type=Path)
    parser.add_argument("--model", choices=MODELS, default="small")
    parser.add_argument("--model-checkout", type=Path, default=Path(__file__).parent / ".model")
    parser.add_argument("--checkpoint", type=Path)
    parser.add_argument("--device", default="cuda:0")
    parser.add_argument("--precision", choices=("fp16", "fp32"), default="fp16")
    parser.add_argument("--inference-size", type=int, default=280)
    resolution = parser.add_mutually_exclusive_group()
    resolution.add_argument("--depth-scale", type=float, default=0.25)
    resolution.add_argument("--depth-size", type=raster)
    parser.add_argument("--depth-fps", type=float)
    parser.add_argument("--depth-codec", choices=ENCODERS, default="hevc")
    parser.add_argument("--depth-bit-depth", choices=(8, 10), type=int)
    parser.add_argument("--quality", type=int, default=16)
    parser.add_argument("--scene-cut", type=float, default=0.35, help="Cut sensitivity, or 0 to disable")
    parser.add_argument("--image-duration", type=float, default=2)
    parser.add_argument("--overwrite", action="store_true")
    options = parser.parse_args()
    if options.depth_bit_depth is None:
        options.depth_bit_depth = 8 if options.depth_codec == "h264" else 10
    if options.depth_codec == "h264" and options.depth_bit_depth != 8:
        parser.error("H.264 is limited to 8-bit for compatibility.")
    if (options.inference_size < 28 or not 0 < options.depth_scale <= 1
            or not 0 <= options.scene_cut <= 1 or not 0 <= options.quality <= 51
            or not 0.1 <= options.image_duration <= 60
            or (options.depth_fps is not None and not 0 < options.depth_fps <= 240)):
        parser.error("Check resolution, depth frame rate, scene cut, image duration, and quality.")
    return options


def main():
    options = arguments()
    try:
        model = VideoDepthAnything(options.model, options.model_checkout, options.checkpoint,
                                   options.device, options.precision, options.inference_size)
        process(options, model)
    except KeyboardInterrupt:
        print("Cancelled.", file=sys.stderr)
        return 130
    except subprocess.CalledProcessError as error:
        print(f"FFmpeg failed with exit code {error.returncode}. See the error above.", file=sys.stderr)
        return 1
    except Exception as error:
        print(f"Depth preprocessing failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
