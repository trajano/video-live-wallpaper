import numpy as np


def aligned_depth(frames, model, output_size, cut_threshold):
    """Yield PTS, duration, and depth with bounded, overlapping model windows."""
    window = []
    pending = None
    previous = None

    def infer_window():
        nonlocal pending
        depth = model.infer([frame[2] for frame in window], output_size)
        if not np.isfinite(depth).all():
            raise ValueError("The model returned non-finite depth. Try FP32 or a smaller inference size.")
        if pending is not None:
            count = len(pending)
            reference = pending[:, ::4, ::4].astype(np.float64)
            current = depth[:count, ::4, ::4].astype(np.float64)
            centered = current - current.mean()
            variance = np.sum(centered ** 2)
            scale = np.sum(centered * (reference - reference.mean())) / variance if variance else 1
            scale = max(0.05, min(20, scale))
            depth = depth * scale + (reference.mean() - current.mean() * scale)
            weight = np.linspace(0, 1, count + 2, dtype=np.float32)[1:-1, None, None]
            depth[:count] = pending * (1 - weight) + depth[:count] * weight
        return depth

    def emit(depth, count):
        for (pts, duration, _), values in zip(window[:count], depth[:count]):
            yield pts, duration, values

    def finish_window():
        if window:
            depth = pending if pending is not None and len(window) == len(pending) else infer_window()
            yield from emit(depth, len(window))

    for frame in frames:
        height, width = frame[2].shape[:2]
        thumbnail = frame[2][::max(1, height // 16), ::max(1, width // 16)].astype(np.float32)
        if previous is not None and cut_threshold and np.mean(np.abs(thumbnail - previous)) / 255 >= cut_threshold:
            yield from finish_window()
            window.clear()
            pending = None
        previous = thumbnail
        window.append(frame)
        if len(window) == model.window_size:
            depth = infer_window()
            count = len(window) - model.overlap
            yield from emit(depth, count)
            pending = depth[count:]
            del window[:count]
    yield from finish_window()
