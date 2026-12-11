package msga.android;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.File;
import java.nio.ByteBuffer;

final class DecodeProbe {
    private static final String TAG = "msga-probe";

    static void run(File file) {
        try {
            MediaExtractor ex = new MediaExtractor();
            ex.setDataSource(file.getPath());
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < ex.getTrackCount(); ++i) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                Log.i(TAG, file.getName() + " track " + i + ": " + f);
                if (mime != null && mime.startsWith("video/") && track < 0) {
                    track = i;
                    format = f;
                }
            }
            ex.release();
            if (format == null)
                return;
            String mime = format.getString(MediaFormat.KEY_MIME);
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
                if (info.isEncoder())
                    continue;
                for (String type : info.getSupportedTypes())
                    if (type.equalsIgnoreCase(mime))
                        probe(file, track, format, info.getName());
            }
        } catch (Exception e) {
            Log.w(TAG, "probe failed: " + e);
        }
    }

    private static void probe(File file, int track, MediaFormat format, String codecName) {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(file.getPath());
            ex.selectTrack(track);
            codec = MediaCodec.createByCodecName(codecName);
            codec.configure(format, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            int frames = 0;
            boolean inputDone = false;
            long start = System.nanoTime();
            while (frames < 60 && System.nanoTime() - start < 20_000_000_000L) {
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer buf = codec.getInputBuffer(in);
                        int n = ex.readSampleData(buf, 0);
                        if (n < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(bi, 10_000);
                if (out >= 0) {
                    codec.releaseOutputBuffer(out, false);
                    ++frames;
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0)
                        break;
                }
            }
            double secs = (System.nanoTime() - start) / 1e9;
            Log.i(TAG, codecName + ": decoded " + frames + " frames in " + String.format("%.2f", secs)
                    + "s (" + String.format("%.1f", frames / secs) + " fps)");
        } catch (Exception e) {
            Log.w(TAG, codecName + ": " + e);
        } finally {
            if (codec != null)
                codec.release();
            ex.release();
        }
    }
}
