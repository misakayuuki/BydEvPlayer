package local.byd.evplayer;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 离线响度分析：把一首歌完整解码一遍，算出"响度"和"峰值"，都是相对数字满幅的 dBFS。
 * 响度用分块能量做：每 400ms 一块，去掉最安静的 20%（前奏、结尾、间隙），其余取平均。
 * 不是标准 LUFS，但对"让歌和歌之间差不多响"够用，而且不依赖任何外部库。
 * 解码很吃 CPU，请在后台线程调用。
 */
final class Loudness {
    /** 单位都是 0.1 dB。 */
    static final class Result {
        final int rmsDb10;
        final int peakDb10;

        Result(int rmsDb10, int peakDb10) {
            this.rmsDb10 = rmsDb10;
            this.peakDb10 = peakDb10;
        }
    }

    /** 单首歌的解码时限，超时就用已解出的部分算，免得一首坏文件卡住整个队列。 */
    private static final long TIME_LIMIT_MS = 25000;
    private static final int BLOCK_MS = 400;

    private Loudness() {}

    /** @return null 表示解不了（格式不支持、没有音轨等）。 */
    static Result analyze(String path) {
        MediaExtractor ex = null;
        MediaCodec codec = null;
        try {
            ex = new MediaExtractor();
            ex.setDataSource(path);
            int track = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    break;
                }
            }
            if (track < 0) return null;
            ex.selectTrack(track);
            MediaFormat inFmt = ex.getTrackFormat(track);
            int channels = inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int sampleRate = inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            codec = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME));
            codec.configure(inFmt, null, null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            long deadline = System.currentTimeMillis() + TIME_LIMIT_MS;
            List<Double> blocks = new ArrayList<>();
            long blockSum = 0;
            int blockCnt = 0;
            int perBlock = Math.max(1, sampleRate * channels * BLOCK_MS / 1000);
            int peak = 0;

            while (System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        java.nio.ByteBuffer in = codec.getInputBuffer(inIdx);
                        int n = ex.readSampleData(in, 0);
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    // 只按 16 位整数 PCM 算；解码器给出别的格式就不算了，免得算出错的结果
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            && of.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT) {
                        return null;
                    }
                    perBlock = Math.max(1, sampleRate * channels * BLOCK_MS / 1000);
                } else if (outIdx >= 0) {
                    if (info.size > 0) {
                        java.nio.ByteBuffer out = codec.getOutputBuffer(outIdx);
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        ShortBuffer sb = out.order(ByteOrder.nativeOrder()).asShortBuffer();
                        while (sb.hasRemaining()) {
                            int v = sb.get();
                            int a = v < 0 ? -v : v;
                            if (a > peak) peak = a;
                            blockSum += (long) v * v;
                            blockCnt++;
                            if (blockCnt >= perBlock) {
                                blocks.add((double) blockSum / blockCnt);
                                blockSum = 0;
                                blockCnt = 0;
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            if (blockCnt > 0) blocks.add((double) blockSum / blockCnt);
            if (blocks.isEmpty() || peak <= 0) return null;

            Collections.sort(blocks);
            int from = (int) (blocks.size() * 0.2);
            double sum = 0;
            int n = 0;
            for (int k = from; k < blocks.size(); k++) {
                sum += blocks.get(k);
                n++;
            }
            double energy = n == 0 ? 0 : sum / n;
            if (energy <= 0) return null;
            int rmsDb10 = (int) Math.round(10 * Math.log10(energy / (32768.0 * 32768.0)) * 10);
            int peakDb10 = (int) Math.round(20 * Math.log10(peak / 32768.0) * 10);
            return new Result(rmsDb10, peakDb10);
        } catch (Throwable e) {
            L.tech("响度分析失败 " + path + "：" + Ref.desc(e));
            return null;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                    // 已经停了就算了
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                    // 释放失败没有补救手段
                }
            }
            if (ex != null) {
                try {
                    ex.release();
                } catch (Throwable ignored) {
                    // 释放失败没有补救手段
                }
            }
        }
    }
}
