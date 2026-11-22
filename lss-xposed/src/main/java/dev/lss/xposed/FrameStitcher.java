package dev.lss.xposed;

import android.graphics.Bitmap;

/**
 * Port of tools/stitchsim/stitchcheck.py — verified there against synthetic ground
 * truth (tools/stitchsim/README.md has the numbers).
 *
 * <p>Assumes vertical-only translation: same width, no rotation, no scale. That
 * covers phone screenshots; it deliberately does not handle maps.
 *
 * <p>Everything works on int[] pixels; no Bitmap.getPixel loops.
 */
public final class FrameStitcher {

    /** Result of aligning a later frame against the previous one. */
    public static final class Match {
        public final boolean ok;
        /** Rows the page scrolled between the two frames, full-res pixels. */
        public final int shift;
        /** Full-res rows of genuine overlap after masking the sticky header. */
        public final int overlap;
        public final double corr;
        public final double mae;
        public final String reason;

        Match(boolean ok, int shift, int overlap, double corr, double mae, String reason) {
            this.ok = ok;
            this.shift = shift;
            this.overlap = overlap;
            this.corr = corr;
            this.mae = mae;
            this.reason = reason;
        }

        @Override
        public String toString() {
            return "Match{ok=" + ok + ", shift=" + shift + ", overlap=" + overlap
                    + ", corr=" + String.format("%.4f", corr)
                    + ", mae=" + String.format("%.2f", mae) + ", " + reason + "}";
        }

        static Match reject(String why) {
            return new Match(false, 0, 0, 0, 0, why);
        }
    }

    private FrameStitcher() {}

    static int[] pixels(Bitmap bmp) {
        int[] p = new int[bmp.getWidth() * bmp.getHeight()];
        bmp.getPixels(p, 0, bmp.getWidth(), 0, 0, bmp.getWidth(), bmp.getHeight());
        return p;
    }

    /** Luma 0..255 from packed ARGB. */
    private static float luma(int argb) {
        return 0.299f * ((argb >> 16) & 0xFF)
                + 0.587f * ((argb >> 8) & 0xFF)
                + 0.114f * (argb & 0xFF);
    }

    /**
     * Row-gradient profile: mean |dLuma/dx| per row, sampled every {@code scale} px.
     * Gradient energy is robust to large flat fills; a plain row-mean would happily
     * match two frames on background colour alone.
     */
    static double[] rowProfile(int[] px, int w, int h, int skipTop, int scale) {
        int rows = (h - skipTop) / scale;
        int cols = w / scale;
        if (rows < 2 || cols < 2) return null;
        double[] prof = new double[rows];
        for (int ry = 0; ry < rows; ry++) {
            int base = (skipTop + ry * scale) * w;
            double sum = 0;
            for (int cx = 0; cx < cols - 1; cx++) {
                int x = cx * scale;
                sum += Math.abs(luma(px[base + x]) - luma(px[base + x + scale]));
            }
            prof[ry] = sum / (cols - 1);
        }
        return prof;
    }

    private static double ncc(double[] x, int xo, double[] y, int yo, int len) {
        double sx = 0, sy = 0;
        for (int i = 0; i < len; i++) {
            sx += x[xo + i];
            sy += y[yo + i];
        }
        double mx = sx / len, my = sy / len;
        double num = 0, dx = 0, dy = 0;
        for (int i = 0; i < len; i++) {
            double a = x[xo + i] - mx;
            double b = y[yo + i] - my;
            num += a * b;
            dx += a * a;
            dy += b * b;
        }
        double den = Math.sqrt(dx * dy);
        return den < 1e-9 ? 0 : num / den;
    }

    /**
     * Align {@code next} (later frame) against {@code prev}. next[0] corresponds to
     * the row that was {@code shift} rows below prev[0].
     */
    public static Match align(Bitmap prev, Bitmap next, int stickyRows) {
        if (prev.getWidth() != next.getWidth()) {
            return Match.reject("width mismatch " + prev.getWidth() + " vs " + next.getWidth());
        }
        int w = prev.getWidth();
        int scale = Config.DOWNSCALE;

        int[] pa = pixels(prev);
        int[] pb = pixels(next);
        double[] ra = rowProfile(pa, prev.getWidth(), prev.getHeight(), stickyRows, scale);
        double[] rb = rowProfile(pb, next.getWidth(), next.getHeight(), stickyRows, scale);
        if (ra == null || rb == null) return Match.reject("frame too small after sticky mask");

        int minOverlapDs = Math.max(4, Config.MIN_OVERLAP_PX / scale);
        int rows = Math.min(ra.length, rb.length);
        double bestCorr = -2, second = -2;
        int bestShift = -1;
        for (int s = 1; s < rows - minOverlapDs; s++) {
            double c = ncc(ra, s, rb, 0, rows - s);
            if (c > bestCorr) {
                second = Math.max(second, bestCorr);
                bestCorr = c;
                bestShift = s;
            } else if (c > second) {
                second = c;
            }
        }
        if (bestShift < 0) return Match.reject("no candidate shift");

        // Full-resolution refinement around the downscaled estimate.
        int centre = bestShift * scale;
        int bestShiftPx = centre;
        double bestMae = Double.MAX_VALUE;
        int bestLen = 0;
        for (int s = Math.max(1, centre - scale * 2); s <= centre + scale * 2; s++) {
            int srcTop = stickyRows + s;
            int n = Math.min(prev.getHeight() - srcTop, next.getHeight() - stickyRows);
            if (n < Config.MIN_OVERLAP_PX) continue;
            long diff = 0;
            for (int y = 0; y < n; y += 2) {
                int ia = (srcTop + y) * w;
                int ib = (stickyRows + y) * w;
                for (int x = 0; x < w; x += 2) {
                    diff += Math.abs((long) luma(pa[ia + x]) - (long) luma(pb[ib + x]));
                }
            }
            long samples = (long) ((n + 1) / 2) * ((w + 1) / 2);
            double mae = samples == 0 ? Double.MAX_VALUE : (double) diff / samples;
            if (mae < bestMae) {
                bestMae = mae;
                bestShiftPx = s;
                bestLen = n;
            }
        }

        boolean ok = bestCorr >= Config.MIN_CORR
                && bestMae <= Config.MAX_MAE
                && bestLen >= Config.MIN_OVERLAP_PX;
        String reason = "accepted";
        if (bestCorr < Config.MIN_CORR) {
            reason = String.format("peak corr %.3f < %.2f (weak texture or no overlap)",
                    bestCorr, Config.MIN_CORR);
        } else if (bestMae > Config.MAX_MAE) {
            reason = String.format("pixel MAE %.2f > %.2f (misaligned or content moved)",
                    bestMae, Config.MAX_MAE);
        } else if (bestLen < Config.MIN_OVERLAP_PX) {
            reason = "insufficient overlap";
        }
        return new Match(ok, bestShiftPx, bestLen, bestCorr, bestMae, reason);
    }

    /**
     * Draw {@code next} onto {@code canvas} at output row {@code dstTop}, dropping the
     * redundant head and alpha-blending the seam.
     *
     * @param coveredUntil output row up to which content is already painted
     * @return the output row just past the newly written content
     */
    public static int composite(Bitmap canvas, Bitmap next, int dstTop, int stickyRows,
                                int coveredUntil, int blend) {
        int w = canvas.getWidth();
        if (next.getWidth() != w) throw new IllegalArgumentException("width mismatch");
        int[] out = pixels(canvas);
        int[] src = pixels(next);

        int dstStart = dstTop + stickyRows;
        int limit = Math.min(canvas.getHeight(), dstTop + next.getHeight());
        int rowsToWrite = limit - dstStart;
        if (rowsToWrite <= 0) return dstStart;

        int overlap = Math.max(0, Math.min(coveredUntil - dstStart, rowsToWrite));
        int ramp = Math.max(1, Math.min(overlap, blend));

        for (int y = 0; y < rowsToWrite; y++) {
            int dRow = (dstStart + y) * w;
            int sRow = (stickyRows + y) * w;
            if (y >= overlap) {
                System.arraycopy(src, sRow, out, dRow, w);
                continue;
            }
            float t = Math.min(1f, (float) y / ramp);   // 0 keep old, 1 take new
            for (int x = 0; x < w; x++) {
                int o = out[dRow + x];
                int n = src[sRow + x];
                int r = (int) (((o >> 16) & 0xFF) * (1 - t) + ((n >> 16) & 0xFF) * t);
                int g = (int) (((o >> 8) & 0xFF) * (1 - t) + ((n >> 8) & 0xFF) * t);
                int b = (int) ((o & 0xFF) * (1 - t) + (n & 0xFF) * t);
                int a = (int) (((o >>> 24) & 0xFF) * (1 - t) + ((n >>> 24) & 0xFF) * t);
                out[dRow + x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        canvas.setPixels(out, 0, w, 0, 0, w, canvas.getHeight());
        return dstStart + rowsToWrite;
    }
}
