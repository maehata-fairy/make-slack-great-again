package msga.android;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

final class CodecPlayer {
    interface Listener {
        void onFailed(String why);
    }

    private static final long TIMEOUT_US = 10_000;
    private static final long LATE_DROP_US = 250_000;

    private final File file;
    private final Surface surface;
    private final Listener listener;
    private final Object lock = new Object();

    private int videoTrack = -1, audioTrack = -1;
    private MediaFormat videoFormat, audioFormat;
    private long durationUs;

    private boolean playing, released, clockStarted;
    private long anchorPosUs, anchorNanos;
    private long seekTargetUs = -1;
    private int seekGeneration;
    private int ended;
    private int tracks;

    private Thread videoThread, audioThread;

    CodecPlayer(File file, Surface surface, Listener listener) throws IOException {
        this.file = file;
        this.surface = surface;
        this.listener = listener;
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(file.getPath());
            for (int i = 0; i < ex.getTrackCount(); ++i) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null)
                    continue;
                if (mime.startsWith("video/") && videoTrack < 0 && surface != null) {
                    videoTrack = i;
                    videoFormat = f;
                } else if (mime.startsWith("audio/") && audioTrack < 0) {
                    audioTrack = i;
                    audioFormat = f;
                }
                if (f.containsKey(MediaFormat.KEY_DURATION))
                    durationUs = Math.max(durationUs, f.getLong(MediaFormat.KEY_DURATION));
            }
        } finally {
            ex.release();
        }
        if (videoTrack < 0 && audioTrack < 0)
            throw new IOException("no playable track");
    }

    boolean hasVideo() {
        return videoTrack >= 0;
    }

    int videoWidth() {
        return rotated() ? dimension(MediaFormat.KEY_HEIGHT) : dimension(MediaFormat.KEY_WIDTH);
    }

    int videoHeight() {
        return rotated() ? dimension(MediaFormat.KEY_WIDTH) : dimension(MediaFormat.KEY_HEIGHT);
    }

    private int dimension(String key) {
        return videoFormat != null && videoFormat.containsKey(key) ? videoFormat.getInteger(key) : 0;
    }

    private boolean rotated() {
        int r = videoFormat != null && videoFormat.containsKey(MediaFormat.KEY_ROTATION)
                ? videoFormat.getInteger(MediaFormat.KEY_ROTATION) : 0;
        return r == 90 || r == 270;
    }

    void start() {
        synchronized (lock) {
            anchorPosUs = 0;
            anchorNanos = System.nanoTime();
            clockStarted = false;
            playing = true;
        }
        if (videoTrack >= 0) {
            ++tracks;
            videoThread = new Thread(this::runVideo, "msga-video");
            videoThread.start();
        }
        if (audioTrack >= 0) {
            ++tracks;
            audioThread = new Thread(this::runAudio, "msga-audio");
            audioThread.start();
        }
    }

    void release() {
        synchronized (lock) {
            released = true;
            lock.notifyAll();
        }
        for (Thread t : new Thread[] {videoThread, audioThread}) {
            if (t == null)
                continue;
            try {
                t.join(2000);
            } catch (InterruptedException ignored) {
            }
        }
    }

    boolean isPlaying() {
        synchronized (lock) {
            return playing;
        }
    }

    long durationMs() {
        return durationUs / 1000;
    }

    long positionMs() {
        synchronized (lock) {
            return Math.min(clockUs(), durationUs) / 1000;
        }
    }

    void play() {
        synchronized (lock) {
            if (playing)
                return;
            if (ended >= tracks && tracks > 0)
                seekLocked(0);
            anchorNanos = System.nanoTime();
            playing = true;
            lock.notifyAll();
        }
    }

    void pause() {
        synchronized (lock) {
            if (!playing)
                return;
            anchorPosUs = clockUs();
            playing = false;
            lock.notifyAll();
        }
    }

    void seekTo(long ms) {
        synchronized (lock) {
            seekLocked(Math.max(0, Math.min(ms * 1000, durationUs)));
        }
    }

    private void seekLocked(long us) {
        seekTargetUs = us;
        ++seekGeneration;
        anchorPosUs = us;
        anchorNanos = System.nanoTime();
        clockStarted = false;
        ended = 0;
        lock.notifyAll();
    }

    private long clockUs() {
        return playing && clockStarted ? anchorPosUs + (System.nanoTime() - anchorNanos) / 1000 : anchorPosUs;
    }

    private void startClockLocked(long ptsUs) {
        if (clockStarted)
            return;
        anchorPosUs = Math.max(ptsUs, anchorPosUs);
        anchorNanos = System.nanoTime();
        clockStarted = true;
        lock.notifyAll();
    }

    private void trackEnded() {
        synchronized (lock) {
            if (++ended >= tracks) {
                anchorPosUs = durationUs;
                playing = false;
            }
            lock.notifyAll();
        }
    }

    private MediaCodec openCodec(MediaFormat format, Surface out) {
        String mime = format.getString(MediaFormat.KEY_MIME);
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
            if (info.isEncoder() || info.getName().endsWith(".secure"))
                continue;
            boolean handles = false;
            for (String type : info.getSupportedTypes())
                handles |= type.equalsIgnoreCase(mime);
            if (!handles)
                continue;
            MediaCodec codec = null;
            try {
                codec = MediaCodec.createByCodecName(info.getName());
                codec.configure(format, out, null, 0);
                codec.start();
                return codec;
            } catch (Exception e) {
                if (codec != null)
                    codec.release();
            }
        }
        return null;
    }

    private boolean waitWhilePaused(int generation) {
        synchronized (lock) {
            while (!released && !playing && seekGeneration == generation) {
                try {
                    lock.wait();
                } catch (InterruptedException e) {
                    return false;
                }
            }
            return !released;
        }
    }

    private boolean feed(MediaExtractor ex, MediaCodec codec) {
        int in = codec.dequeueInputBuffer(TIMEOUT_US);
        if (in < 0)
            return false;
        ByteBuffer buf = codec.getInputBuffer(in);
        int n = buf == null ? -1 : ex.readSampleData(buf, 0);
        if (n < 0) {
            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            return true;
        }
        codec.queueInputBuffer(in, 0, n, ex.getSampleTime(), 0);
        ex.advance();
        return false;
    }

    private void runVideo() {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(file.getPath());
            ex.selectTrack(videoTrack);
            codec = openCodec(videoFormat, surface);
            if (codec == null) {
                listener.onFailed("no decoder for " + videoFormat.getString(MediaFormat.KEY_MIME));
                return;
            }
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            int generation;
            synchronized (lock) {
                generation = seekGeneration;
            }
            while (true) {
                long target;
                synchronized (lock) {
                    if (released)
                        break;
                    target = seekTargetUs;
                    if (seekGeneration != generation) {
                        generation = seekGeneration;
                        ex.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        codec.flush();
                        inputDone = outputDone = false;
                    }
                }
                if (outputDone) {
                    synchronized (lock) {
                        if (!released && seekGeneration == generation)
                            lock.wait(200);
                    }
                    continue;
                }
                if (!inputDone)
                    inputDone = feed(ex, codec);
                int out = codec.dequeueOutputBuffer(bi, TIMEOUT_US);
                if (out < 0)
                    continue;
                boolean eos = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                long pts = bi.presentationTimeUs;
                boolean render = !eos && pts >= target;
                if (render) {
                    if (!waitWhilePaused(generation)) {
                        codec.releaseOutputBuffer(out, false);
                        break;
                    }
                    long late = 0;
                    synchronized (lock) {
                        if (seekGeneration != generation) {
                            codec.releaseOutputBuffer(out, false);
                            continue;
                        }
                        startClockLocked(pts);
                        long wait = pts - clockUs();
                        while (wait > 2000 && playing && !released && seekGeneration == generation) {
                            lock.wait(Math.max(1, wait / 1000));
                            wait = pts - clockUs();
                        }
                        if (released || seekGeneration != generation) {
                            codec.releaseOutputBuffer(out, false);
                            continue;
                        }
                        late = -wait;
                    }
                    codec.releaseOutputBuffer(out, late < LATE_DROP_US);
                } else {
                    codec.releaseOutputBuffer(out, false);
                }
                if (eos) {
                    outputDone = true;
                    trackEnded();
                }
            }
        } catch (Exception e) {
            Log.w("msga", "viewer: video playback: " + e);
            listener.onFailed(e.toString());
        } finally {
            if (codec != null)
                codec.release();
            ex.release();
        }
    }

    private void runAudio() {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        AudioTrack track = null;
        try {
            ex.setDataSource(file.getPath());
            ex.selectTrack(audioTrack);
            codec = openCodec(audioFormat, null);
            if (codec == null) {
                Log.w("msga", "viewer: no decoder for " + audioFormat.getString(MediaFormat.KEY_MIME));
                trackEnded();
                return;
            }
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false, trackPlaying = false;
            int generation;
            synchronized (lock) {
                generation = seekGeneration;
            }
            while (true) {
                long target;
                boolean wantPlay;
                synchronized (lock) {
                    if (released)
                        break;
                    target = seekTargetUs;
                    wantPlay = playing;
                    if (seekGeneration != generation) {
                        generation = seekGeneration;
                        ex.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        codec.flush();
                        if (track != null) {
                            track.pause();
                            track.flush();
                            trackPlaying = false;
                        }
                        inputDone = outputDone = false;
                    }
                }
                if (track != null && wantPlay != trackPlaying) {
                    if (wantPlay)
                        track.play();
                    else
                        track.pause();
                    trackPlaying = wantPlay;
                }
                if (!wantPlay || outputDone) {
                    synchronized (lock) {
                        if (!released && seekGeneration == generation && playing == wantPlay)
                            lock.wait(200);
                    }
                    continue;
                }
                if (!inputDone)
                    inputDone = feed(ex, codec);
                int out = codec.dequeueOutputBuffer(bi, TIMEOUT_US);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = codec.getOutputFormat();
                    if (track != null)
                        track.release();
                    track = openTrack(f);
                    trackPlaying = false;
                    continue;
                }
                if (out < 0)
                    continue;
                ByteBuffer pcm = codec.getOutputBuffer(out);
                if (track == null)
                    track = openTrack(codec.getOutputFormat());
                if (pcm != null && bi.size > 0 && bi.presentationTimeUs >= target) {
                    if (!trackPlaying) {
                        track.play();
                        trackPlaying = true;
                    }
                    synchronized (lock) {
                        startClockLocked(bi.presentationTimeUs);
                    }
                    pcm.position(bi.offset);
                    pcm.limit(bi.offset + bi.size);
                    track.write(pcm, bi.size, AudioTrack.WRITE_BLOCKING);
                }
                codec.releaseOutputBuffer(out, false);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                    trackEnded();
                }
            }
        } catch (Exception e) {
            Log.w("msga", "viewer: audio playback: " + e);
            trackEnded();
        } finally {
            if (track != null)
                track.release();
            if (codec != null)
                codec.release();
            ex.release();
        }
    }

    private static AudioTrack openTrack(MediaFormat f) {
        int rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        int encoding = f.containsKey(MediaFormat.KEY_PCM_ENCODING)
                ? f.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
        int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO
                : channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO
                : AudioFormat.CHANNEL_OUT_5POINT1;
        int min = AudioTrack.getMinBufferSize(rate, mask, encoding);
        return new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(mask)
                        .setEncoding(encoding)
                        .build())
                .setBufferSizeInBytes(Math.max(min * 2, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
    }
}
