package ai.onezion.phoneclip;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Encodes one PCM16 mono 16 kHz chunk to AAC-LC in an .m4a container
 * (~48 kbps). The drive loop and its give-up rules (no-progress timeout over
 * the whole loop, thread interrupt, any exception) live in the host-tested
 * {@link AacEncodeLoop}; this class is only the MediaCodec + MediaMuxer side.
 *
 * Returns false on any failure, after codec and muxer are released and the
 * partial file is deleted; the caller then writes a WAV for that chunk. This
 * class never logs: the caller logs only the fallback.
 */
final class AacChunkEncoder {
    private static final String MIME = "audio/mp4a-latm";
    private static final int BITRATE = 48_000;

    private AacChunkEncoder() {}

    static boolean encode(short[] pcm, int offset, int length, File out) {
        if (pcm == null || length <= 0 || out == null) return false;
        boolean ok = false;
        try {
            Android codec = new Android(out); // releases itself if setup fails
            ok = AacEncodeLoop.encode(codec, pcm, offset, length,
                    AacEncodeLoop.NO_PROGRESS_TIMEOUT_MS, System::currentTimeMillis);
        } catch (Throwable t) {
            ok = false;
        } finally {
            if (!ok) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
            }
        }
        return ok;
    }

    /** MediaCodec encoder + MediaMuxer behind {@link AacEncodeLoop.Codec}. */
    private static final class Android implements AacEncodeLoop.Codec {
        private final File out;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private MediaCodec enc;
        private MediaMuxer mux;
        private boolean encStarted;
        private boolean muxStarted;
        private boolean muxStopped;
        private int track = -1;

        Android(File out) throws IOException {
            this.out = out;
            try {
                MediaFormat format = MediaFormat.createAudioFormat(
                        MIME, AudioSegmenter.SAMPLE_RATE, 1);
                format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
                format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
                enc = MediaCodec.createEncoderByType(MIME);
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();
                encStarted = true;
                mux = new MediaMuxer(out.getPath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } catch (IOException | RuntimeException e) {
                release();
                throw e;
            }
        }

        @Override public int dequeueInput(long timeoutUs) {
            return enc.dequeueInputBuffer(timeoutUs);
        }

        @Override public int queueInput(int index, short[] pcm, int offset, int count,
                                        long ptsUs) {
            ByteBuffer buf = enc.getInputBuffer(index);
            if (buf == null) return 0;
            buf.clear();
            int n = Math.min(count, buf.remaining() / 2);
            if (n <= 0) return 0;
            // MediaCodec PCM is native order; every Android ABI is little-endian.
            buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, offset, n);
            enc.queueInputBuffer(index, 0, n * 2, ptsUs, 0);
            return n;
        }

        @Override public void queueEndOfStream(int index, long ptsUs) {
            enc.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        }

        @Override public int dequeueOutput(long timeoutUs) {
            int index = enc.dequeueOutputBuffer(info, timeoutUs);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                return AacEncodeLoop.FORMAT_CHANGED;
            }
            return index >= 0 ? index : AacEncodeLoop.TRY_AGAIN;
        }

        @Override public boolean outputFormatChanged() {
            if (muxStarted) return false;
            track = mux.addTrack(enc.getOutputFormat());
            mux.start();
            muxStarted = true;
            return true;
        }

        @Override public boolean writeOutput(int index) {
            ByteBuffer buf = enc.getOutputBuffer(index);
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                info.size = 0;
            }
            if (info.size > 0 && buf != null && muxStarted) {
                buf.position(info.offset);
                buf.limit(info.offset + info.size);
                mux.writeSampleData(track, buf, info);
            }
            enc.releaseOutputBuffer(index, false);
            return (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        }

        @Override public boolean finish() {
            if (!muxStarted) return false;
            mux.stop();
            muxStopped = true;
            return out.length() > 0;
        }

        /** Idempotent; each step is isolated so one failure cannot leak the rest. */
        @Override public void release() {
            if (enc != null) {
                if (encStarted) {
                    try {
                        enc.stop();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    enc.release();
                } catch (Exception ignored) {
                }
                enc = null;
            }
            if (mux != null) {
                if (muxStarted && !muxStopped) {
                    try {
                        mux.stop();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    mux.release();
                } catch (Exception ignored) {
                }
                mux = null;
            }
        }
    }
}
