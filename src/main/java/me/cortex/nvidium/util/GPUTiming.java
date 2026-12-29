package me.cortex.nvidium.util;

import me.cortex.nvidium.backend.IRenderBackend;
import me.cortex.nvidium.backend.ITimestampQuerySet;

public class GPUTiming {
    private static final int SPAN_BEGIN = 0;
    private static final int SPAN_END = 1;

    private boolean insideSpan;
    private int index = 0;
    private int count = 0;
    private long total = 0;
    private final long[] samples = new long[100];
    private final ITimestampQuerySet timingSet;

    public GPUTiming(IRenderBackend backend) {
        this.timingSet = backend.createTimestampQuerySet();
    }

    /** Call before and after the work to time; what lies between two such pairs is not counted. */
    public void marker() {
        this.timingSet.capture(insideSpan ? SPAN_END : SPAN_BEGIN);
        insideSpan = !insideSpan;
    }

    private void addSample(long timeNs) {
        total -= samples[index];
        samples[index] = timeNs;
        total += timeNs;

        index = (index + 1) % samples.length;
        if (count < samples.length) {
            count++;
        }
    }

    public double getAverageMs() {
        return count == 0 ? 0 : (total / count) / 1_000_000.0;
    }

    /** Closes one sample: the sum of all spans marked since the last call. */
    public void tick() {
        this.timingSet.download((meta, data) -> {
            long sum = 0;
            boolean any = false;
            for (int i = 1; i < meta.length; i++) {
                if (meta[i - 1] == SPAN_BEGIN && meta[i] == SPAN_END) {
                    sum += data[i] - data[i - 1];
                    any = true;
                }
            }
            if (any) {
                this.addSample(sum);
            }
        });
        this.timingSet.tick();
    }

    public void free() {
        this.timingSet.free();
    }
}
