from pathlib import Path
import sys

import numpy as np


MODELS = {
    "small": ("vits", 64, [48, 96, 192, 384]),
    "base": ("vitb", 128, [96, 192, 384, 768]),
    "large": ("vitl", 256, [256, 512, 1024, 1024]),
}


class VideoDepthAnything:
    """Return relative inverse depth in the requested output raster."""

    window_size = 32
    overlap = 8

    def __init__(self, variant, checkout, checkpoint, device, precision, size):
        import torch
        import cv2

        checkout = Path(checkout).resolve()
        if not (checkout / "video_depth_anything" / "video_depth.py").is_file():
            raise ValueError(f"Video Depth Anything checkout missing at {checkout}")
        sys.path.insert(0, str(checkout))
        from video_depth_anything.video_depth import VideoDepthAnything as Network
        from video_depth_anything.util.transform import NormalizeImage, PrepareForNet, Resize

        self.torch = torch
        self.device = torch.device(device)
        self.fp16 = precision == "fp16"
        if self.device.type == "cuda" and not torch.cuda.is_available():
            raise ValueError("CUDA is unavailable. Install CUDA-enabled PyTorch and check the NVIDIA driver.")
        if self.device.type != "cuda" and self.fp16:
            raise ValueError("Use --precision fp32 with --device cpu.")
        encoder, features, channels = MODELS[variant]
        if checkpoint is None:
            from huggingface_hub import hf_hub_download

            checkpoint = hf_hub_download(
                repo_id=f"depth-anything/Video-Depth-Anything-{variant.title()}",
                filename=f"video_depth_anything_{encoder}.pth",
                cache_dir=str(checkout.parent / ".cache" / "checkpoints"),
            )
        self.network = Network(encoder=encoder, features=features, out_channels=channels)
        self.network.load_state_dict(torch.load(checkpoint, map_location="cpu", weights_only=True))
        self.network.to(self.device).eval()
        self.size = size
        self.resize = Resize
        self.interpolation = cv2.INTER_CUBIC
        self.normalize = NormalizeImage(mean=[0.485, 0.456, 0.406], std=[0.229, 0.224, 0.225])
        self.prepare = PrepareForNet()

    def infer(self, frames, output_size):
        torch = self.torch
        height, width = frames[0].shape[:2]
        aspect = max(height, width) / min(height, width)
        size = max(28, round(self.size * min(1, (16 / 9) / aspect) / 14) * 14)
        resize = self.resize(size, size, resize_target=False, keep_aspect_ratio=True,
                             ensure_multiple_of=14, resize_method="lower_bound",
                             image_interpolation_method=self.interpolation)
        tensors = [
            self.prepare(self.normalize(resize({"image": frame.astype(np.float32) / 255})))["image"]
            for frame in frames
        ]
        tensors.extend([tensors[-1]] * (self.window_size - len(tensors)))
        batch = torch.from_numpy(np.stack(tensors))[None].to(self.device)
        with torch.inference_mode():
            with torch.autocast(self.device.type, dtype=torch.float16, enabled=self.fp16):
                prediction = self.network(batch)[0, :len(frames)]
            depth = torch.nn.functional.interpolate(
                prediction[:, None].float(), size=output_size, mode="bilinear", align_corners=False
            )
        return depth[:, 0].cpu().numpy()

    def peak_vram(self):
        if self.device.type == "cuda":
            return self.torch.cuda.max_memory_allocated(self.device)
        return None
