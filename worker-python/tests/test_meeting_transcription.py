import wave

import numpy as np
import pytest

from app.meeting_transcription import RATE, WINDOW, MAX_SAMPLES, pcm_windows


def write_audio(path, data, rate):
    with wave.open(str(path), "wb") as stream:
        stream.setparams((1, 2, rate, 0, "NONE", "NONE"))
        stream.writeframes(data.tobytes())


@pytest.mark.parametrize("rate", [16000, 22050])
def test_resume_after_each_checkpoint_preserves_exact_pcm(tmp_path, rate):
    path = tmp_path / "recording.wav"
    audio = np.random.default_rng(48).integers(-1024, 1024, 250 * rate, dtype=np.int16)
    audio[117 * rate:118 * rate] = 0
    write_audio(path, audio, rate)
    windows = list(pcm_windows(path, 0))
    assert len(windows) == 3
    assert [done for _, _, done in windows] == [False, False, True]
    assert windows[0][0] == 0
    assert 117 * RATE <= windows[1][0] <= 118 * RATE
    for i, (cursor, pcm, _) in enumerate(windows):
        assert 0 < len(pcm) <= 2 * WINDOW
        if i:
            start, prev, _ = windows[i - 1]
            assert cursor == start + len(prev) // 2
            assert list(pcm_windows(path, cursor)) == windows[i:]
    if rate == RATE:
        assert b"".join(block[1] for block in windows) == audio.tobytes()


def test_invalid_and_past_end_offsets_are_not_accepted_as_complete(tmp_path):
    path = tmp_path / "recording.wav"
    write_audio(path, np.zeros(RATE, dtype=np.int16), RATE)
    for offset in (-1, RATE, MAX_SAMPLES):
        with pytest.raises(ValueError):
            list(pcm_windows(path, offset))


def test_large_upload_is_read_directly_from_anonymous_spool(tmp_path):
    from tempfile import SpooledTemporaryFile

    path = tmp_path / "recording.wav"
    audio = np.ones(RATE * 40, dtype=np.int16)
    write_audio(path, audio, RATE)
    with SpooledTemporaryFile(max_size=1024 * 1024) as upload:
        upload.write(path.read_bytes())
        upload.seek(0)
        assert list(pcm_windows(upload, RATE, "wav")) == [(RATE, audio[RATE:].tobytes(), True)]
