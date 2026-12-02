from contextlib import redirect_stdout
from fractions import Fraction
from io import StringIO
import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest

import numpy as np

from temporal import aligned_depth
from wallpaper_depth import ffmpeg, process, TRACK_MARKER


class FixtureModel:
    window_size = 8
    overlap = 3

    def __init__(self):
        self.calls = 0
        self.input_shape = None

    def infer(self, frames, size):
        self.calls += 1
        self.input_shape = frames[0].shape
        gradient = np.linspace(0, 1, num=size[0] * size[1], dtype=np.float32).reshape(size)
        return np.stack([gradient / self.calls + self.calls for _ in frames])

    def peak_vram(self):
        return None


def probe(source, *options):
    result = subprocess.check_output(["ffprobe", "-v", "error", *options, "-of", "json", str(source)])
    return json.loads(result)


class DepthTests(unittest.TestCase):
    def test_windows_preserve_frame_order_and_align_scale(self):
        model = FixtureModel()
        rgb = np.zeros((16, 16, 3), dtype=np.uint8)
        frames = [(i * 10, 10, rgb) for i in range(25)]
        depths = list(aligned_depth(frames, model, (16, 16), 0))
        self.assertGreater(model.calls, 1)
        self.assertEqual([pts for pts, _, _ in depths], list(range(0, 250, 10)))
        for _, _, values in depths:
            np.testing.assert_allclose(values, depths[0][2], atol=2e-6)

    def test_scene_cut_resets_alignment(self):
        model = FixtureModel()
        frames = [(i, 1, np.full((16, 16, 3), 0 if i < 5 else 255, dtype=np.uint8)) for i in range(10)]
        depths = list(aligned_depth(frames, model, (16, 16), 0.35))
        self.assertEqual(model.calls, 2)
        self.assertEqual([pts for pts, _, _ in depths], list(range(10)))
        self.assertGreater(depths[5][2][0, 0], depths[4][2][0, 0])

    def setup_options(self, source):
        return SimpleNamespace(input=source, output=source.with_suffix(".depth.mp4"), overwrite=False,
                               inference_size=56, depth_size=(16, 24), depth_scale=0.25,
                               depth_fps=None, scene_cut=0, depth_codec="h264", depth_bit_depth=8,
                               quality=0, model="small", image_duration=2)

    def test_portrait_vfr_mux_preserves_video_and_audio_packets(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as directory:
            source = Path(directory) / "colour.mp4"
            ffmpeg("-f", "lavfi", "-i", "testsrc2=s=64x96:r=25:d=1",
                   "-f", "lavfi", "-i", "sine=d=1", "-vf", r"select=not(eq(mod(n\,3)\,1))",
                   "-fps_mode", "vfr", "-c:v", "libx264", "-c:a", "aac", source)
            options = self.setup_options(source)
            with redirect_stdout(StringIO()):
                process(options, FixtureModel())
            details = probe(options.output, "-show_streams", "-show_format")
            colour, depth, audio = details["streams"]
            self.assertEqual((colour["width"], colour["height"]), (64, 96))
            self.assertEqual(depth["tags"]["handler_name"], TRACK_MARKER)
            self.assertEqual(colour["disposition"]["default"], 1)
            self.assertEqual(depth["disposition"]["default"], 0)
            self.assertEqual(int(depth["id"], 16), 2)
            self.assertEqual(audio["codec_type"], "audio")
            metadata = json.loads(details["format"]["tags"]["wallpaper_depth"])
            self.assertEqual(metadata["depth_track_id"], 2)
            packet_options = ("-show_packets", "-show_data_hash", "sha256")
            for stream in ("v:0", "a:0"):
                original = probe(source, "-select_streams", stream, *packet_options)["packets"]
                copied = probe(options.output, "-select_streams", stream, *packet_options)["packets"]
                self.assertEqual([(p["pts_time"], p["data_hash"]) for p in original],
                                 [(p["pts_time"], p["data_hash"]) for p in copied])
            colour_pts = sorted(Fraction(p["pts_time"]) for p in
                                probe(source, "-select_streams", "v:0", *packet_options)["packets"])
            depth_pts = [Fraction(p["pts_time"]) for p in
                         probe(options.output, "-select_streams", "v:1", *packet_options)["packets"]]
            self.assertEqual(depth_pts, colour_pts)

    def test_still_has_two_tracks_and_requested_duration(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as directory:
            source = Path(directory) / "still.png"
            ffmpeg("-f", "lavfi", "-i", "testsrc2=s=64x96", "-frames:v", "1", source)
            options = self.setup_options(source)
            with redirect_stdout(StringIO()):
                process(options, FixtureModel())
            streams = probe(options.output, "-show_streams")["streams"]
            self.assertEqual([float(stream["duration"]) for stream in streams], [2, 2])
            self.assertEqual([stream["nb_frames"] for stream in streams], ["1", "1"])
            self.assertTrue(source.exists())

    def test_depth_luma_uses_limited_range_and_neutral_chroma(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as directory:
            source = Path(directory) / "still.png"
            ffmpeg("-f", "lavfi", "-i", "testsrc2=s=64x96", "-frames:v", "1", source)
            options = self.setup_options(source)
            with redirect_stdout(StringIO()):
                process(options, FixtureModel())
            raw = subprocess.check_output([
                "ffmpeg", "-v", "error", "-i", str(options.output), "-map", "0:v:1",
                "-c:v", "rawvideo", "-f", "rawvideo", "-",
            ])
            pixels = 16 * 24
            self.assertEqual((min(raw[:pixels]), max(raw[:pixels])), (16, 235))
            self.assertEqual(set(raw[pixels:]), {128})

    def test_rotated_source_retains_transform_and_reduced_depth_timing(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as directory:
            landscape = Path(directory) / "landscape.mp4"
            source = Path(directory) / "rotated.mp4"
            ffmpeg("-f", "lavfi", "-i", "testsrc2=s=96x64:r=25:d=1", "-c:v", "libx264", landscape)
            ffmpeg("-display_rotation", "90", "-i", landscape, "-c", "copy", source)
            options = self.setup_options(source)
            options.depth_fps = 10
            options.depth_size = (24, 16)
            model = FixtureModel()
            with redirect_stdout(StringIO()):
                process(options, model)
            self.assertEqual(model.input_shape, (96, 64, 3))
            colour, depth = probe(options.output, "-show_streams")["streams"]
            self.assertEqual(colour["side_data_list"][0]["rotation"], 90)
            self.assertEqual((depth["width"], depth["height"]), (24, 16))
            self.assertEqual(int(depth["nb_frames"]), 10)
            self.assertEqual(Fraction(depth["duration"]), Fraction(colour["duration"]))


if __name__ == "__main__":
    unittest.main()
