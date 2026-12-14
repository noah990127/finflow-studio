"""Bounded PCM windows with deterministic, sample-based restart points."""

from itertools import chain
from pathlib import Path
from typing import BinaryIO, Iterator

from .config import settings

RATE = 16_000
WINDOW = 120 * RATE
MAX_SAMPLES = 12 * 3600 * RATE


def pcm_windows(path: Path | BinaryIO, offset: int, media_format: str | None = None) -> Iterator[tuple[int, bytes, bool]]:
    import av
    import numpy as np

    if not 0 <= offset < MAX_SAMPLES:
        raise ValueError("无效的转写进度")
    # Seek by decoding rather than compressed PTS: no dropped or overlapping
    # samples on codecs with priming frames, sparse indices or variable rates.
    resampler = av.AudioResampler(format="s16", layout="mono", rate=RATE)
    start = offset
    count = 0
    buffer = bytearray()
    with av.open(str(path) if isinstance(path, Path) else path, mode="r", metadata_errors="ignore",
                 format=media_format, options={"protocol_whitelist": "file" if isinstance(path, Path) else ""}) as source:
        if source.format.name not in {"wav", "mp3", "mov,mp4,m4a,3gp,3g2,mj2", "matroska,webm"}:
            raise ValueError("不支持该录音编码")
        for frame in chain(source.decode(audio=0), [None]):
            if frame is not None:
                frame.pts = None
            for output in resampler.resample(frame):
                skip = max(0, offset - count)
                count += output.samples
                if count > MAX_SAMPLES:
                    raise ValueError("录音超过十二小时，请分场次上传")
                if skip >= output.samples:
                    continue
                buffer.extend(output.to_ndarray().reshape(-1)[skip:].tobytes())
                while len(buffer) > WINDOW * 2:
                    # Prefer the quietest 100 ms in the final five seconds.
                    search = WINDOW - RATE * 5
                    tail = np.frombuffer(buffer[2 * search:2 * WINDOW], dtype=np.int16)
                    energy = np.abs(tail.astype(np.float32)).reshape(-1, RATE // 10).mean(axis=1)
                    cut = search + int(energy.argmin()) * (RATE // 10) + RATE // 20
                    yield start, bytes(buffer[:cut * 2]), False
                    del buffer[:cut * 2]
                    start += cut
    if not buffer:
        raise ValueError("录音为空或无法从该位置继续")
    yield start, bytes(buffer), True


def transcribe(path: BinaryIO, offset: int, media_format: str) -> Iterator[dict]:
    import numpy as np
    from faster_whisper import WhisperModel

    model = None
    for start, pcm, done in pcm_windows(path, offset, media_format):
        if model is None:
            model = WhisperModel(settings.whisper_model, device=settings.whisper_device,
                                 compute_type=settings.whisper_compute_type)
        audio = np.frombuffer(pcm, dtype=np.int16).astype(np.float32) / 32768.0
        segments, _ = model.transcribe(audio, vad_filter=True, beam_size=5)
        end = start + len(audio)
        excerpts = []
        for segment in segments:
            text = segment.text.strip()
            if text:
                sample = min(end - 1, start + max(0, round(segment.start * RATE)))
                excerpts.append({"sample": sample, "text": text})
        yield {"start": start, "end": end, "done": done, "segments": excerpts}
