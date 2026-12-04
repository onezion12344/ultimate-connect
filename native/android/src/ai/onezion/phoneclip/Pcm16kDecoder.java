package ai.onezion.phoneclip;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Streams the first audio track of an already-open source descriptor (audio or
 * video container) through MediaCodec, downmixes to mono and resamples to
 * 16 kHz PCM16.
 *
 * The caller opens the ParcelFileDescriptor while its read grant is valid and
 * keeps it open for the whole decode; the decoder never closes it. Only
 * codec-sized buffers are held in memory; the source file is never read whole.
 */
final class Pcm16kDecoder {
    private static final String TAG = "PhoneClip";
    static final int TARGET_RATE = AudioSegmenter.SAMPLE_RATE;

    interface Sink {
        void onSamples(short[] pcm, int count);
    }

    /** Reports the container duration as soon as the track format is known. */
    interface Info {
        void onDurationMs(long ms);
    }

    static long decode(ParcelFileDescriptor source, Sink sink) throws Exception {
        return decode(source, sink, null);
    }

    /**
     * @return source duration in ms when the container reports it, otherwise
     *         the duration implied by the decoded samples
     */
    static long decode(ParcelFileDescriptor source, Sink sink, Info info) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(source.getFileDescriptor());
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    format = f;
                    break;
                }
            }
            if (track < 0 || format == null) throw new IOException("没有音轨");
            extractor.selectTrack(track);

            long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                    ? format.getLong(MediaFormat.KEY_DURATION) : 0L;
            if (durationUs > 0 && info != null) info.onDurationMs(durationUs / 1000L);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime == null) throw new IOException("音轨格式未知");

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            Resampler resampler = null;
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone) {
                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(10000);
                    if (inIndex >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIndex);
                        int size = in == null ? -1 : extractor.readSampleData(in, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size,
                                    extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(bufferInfo, 10000);
                if (outIndex >= 0) {
                    if (bufferInfo.size > 0) {
                        if (resampler == null) {
                            throw new IOException("解码器没有报告输出格式");
                        }
                        ByteBuffer out = codec.getOutputBuffer(outIndex);
                        if (out != null) {
                            out.order(ByteOrder.LITTLE_ENDIAN);
                            resampler.feed(out, bufferInfo.offset, bufferInfo.size, sink);
                        }
                    }
                    boolean eos = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outIndex, false);
                    if (eos) outputDone = true;
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFormat = codec.getOutputFormat();
                    int rate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    int channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    int encoding = outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ? outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            : AudioFormat.ENCODING_PCM_16BIT;
                    resampler = new Resampler(rate, channels, encoding);
                } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER
                        || outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    // keep pumping
                }
            }
            long produced = resampler == null ? 0 : resampler.produced;
            if (resampler != null) resampler.flush(sink);
            if (durationUs > 0) return durationUs / 1000L;
            return produced * 1000L / TARGET_RATE;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                codec.release();
            }
            extractor.release();
        }
    }

    /** Downmix + linear-interpolation resampler, stateful across codec buffers. */
    private static final class Resampler {
        private final int sourceRate;
        private final int channels;
        private final int encoding;
        private final double step;
        private double position;
        private short[] mono = new short[4096];
        private short[] out = new short[4096];
        private int outCount;
        long produced;

        Resampler(int sourceRate, int channels, int encoding) {
            this.sourceRate = sourceRate <= 0 ? TARGET_RATE : sourceRate;
            this.channels = channels <= 0 ? 1 : channels;
            this.encoding = encoding;
            this.step = this.sourceRate / (double) TARGET_RATE;
        }

        void feed(ByteBuffer buffer, int offset, int size, Sink sink) throws IOException {
            int bytesPerSample;
            if (encoding == AudioFormat.ENCODING_PCM_FLOAT) bytesPerSample = 4;
            else if (encoding == AudioFormat.ENCODING_PCM_16BIT) bytesPerSample = 2;
            else throw new IOException("不支持的 PCM 编码 " + encoding);
            int frameBytes = bytesPerSample * channels;
            int frames = size / frameBytes;
            if (frames <= 0) return;
            if (mono.length < frames) mono = new short[frames];

            for (int f = 0; f < frames; f++) {
                int base = offset + f * frameBytes;
                double sum = 0;
                for (int ch = 0; ch < channels; ch++) {
                    if (bytesPerSample == 4) {
                        sum += buffer.getFloat(base + ch * 4) * 32767.0;
                    } else {
                        sum += buffer.getShort(base + ch * 2);
                    }
                }
                int sample = (int) Math.round(sum / channels);
                if (sample > Short.MAX_VALUE) sample = Short.MAX_VALUE;
                if (sample < Short.MIN_VALUE) sample = Short.MIN_VALUE;
                mono[f] = (short) sample;
            }
            resample(frames, sink);
        }

        private void resample(int frames, Sink sink) {
            if (sourceRate == TARGET_RATE) {
                sink.onSamples(mono, frames);
                produced += frames;
                return;
            }
            double p = position;
            while (p < frames) {
                int i = (int) p;
                double frac = p - i;
                double a = mono[i];
                double b = i + 1 < frames ? mono[i + 1] : a;
                int v = (int) Math.round(a + (b - a) * frac);
                if (v > Short.MAX_VALUE) v = Short.MAX_VALUE;
                if (v < Short.MIN_VALUE) v = Short.MIN_VALUE;
                out[outCount++] = (short) v;
                produced++;
                if (outCount == out.length) {
                    sink.onSamples(out, outCount);
                    outCount = 0;
                }
                p += step;
            }
            position = p - frames;
        }

        /** Emit the sub-buffer tail that did not reach a full out[] chunk. */
        void flush(Sink sink) {
            if (outCount > 0) {
                sink.onSamples(out, outCount);
                outCount = 0;
            }
        }
    }
}
