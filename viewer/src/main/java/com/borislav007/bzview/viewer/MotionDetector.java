package com.borislav007.bzview.viewer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Finds moving areas in the live picture. Each frame, reduced to a small grayscale grid, is
 * compared with a slowly adapting background; grid cells that changed enough are joined into
 * regions. Runs on the viewer only; the camera knows nothing about it.
 */
final class MotionDetector {

    /** How easily motion is flagged: pixel change needed, changed pixels per cell, cells per region. */
    enum Sensitivity {
        LOW(40, 8, 5),
        MEDIUM(26, 5, 3),
        HIGH(18, 4, 2);

        final int pixelDelta;
        final int pixelsPerCell;
        final int cellsPerRegion;

        Sensitivity(int pixelDelta, int pixelsPerCell, int cellsPerRegion) {
            this.pixelDelta = pixelDelta;
            this.pixelsPerCell = pixelsPerCell;
            this.cellsPerRegion = cellsPerRegion;
        }
    }

    /** A moving area, as fractions (0..1) of the picture width and height. */
    static final class Region {
        final float left;
        final float top;
        final float right;
        final float bottom;

        Region(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    private static final int CELL = 4;
    /**
     * A new frame moves the background this far toward itself. Fast enough that the place an
     * object just left stops looking changed within a few frames (no long trail), and that
     * something standing still stops being highlighted after about a third of a second.
     */
    private static final float BACKGROUND_RATE = 0.35f;
    /** When this share of the picture changes at once it is a light or camera change, not motion. */
    private static final float GLOBAL_CHANGE = 0.55f;
    private static final int MAX_REGIONS = 6;
    /** A highlight stays this long after the motion stops, so it does not flicker. */
    private static final long HOLD_MS = 500;

    private float[] background;
    private int width;
    private int height;
    private List<Region> held = Collections.emptyList();
    private long heldAtMs;

    void reset() {
        background = null;
        held = Collections.emptyList();
    }

    /**
     * @param luma  brightness of every pixel (0..255), row by row
     * @param nowMs a monotonic clock in milliseconds
     * @return the moving areas right now (possibly kept from a moment ago), never null
     */
    List<Region> detect(int[] luma, int w, int h, Sensitivity sensitivity, long nowMs) {
        if (background == null || w != width || h != height) {
            width = w;
            height = h;
            background = new float[w * h];
            for (int i = 0; i < background.length; i++) {
                background[i] = luma[i];
            }
            held = Collections.emptyList();
            return held;
        }

        int cols = w / CELL;
        int rows = h / CELL;
        int[] changed = new int[cols * rows];
        for (int y = 0; y < rows * CELL; y++) {
            int rowStart = y * w;
            int cellRow = (y / CELL) * cols;
            for (int x = 0; x < cols * CELL; x++) {
                float diff = luma[rowStart + x] - background[rowStart + x];
                if (diff >= sensitivity.pixelDelta || diff <= -sensitivity.pixelDelta) {
                    changed[cellRow + x / CELL]++;
                }
            }
        }
        boolean[] moving = new boolean[cols * rows];
        int movingCells = 0;
        for (int i = 0; i < moving.length; i++) {
            if (changed[i] >= sensitivity.pixelsPerCell) {
                moving[i] = true;
                movingCells++;
            }
        }

        for (int i = 0; i < background.length; i++) {
            background[i] += (luma[i] - background[i]) * BACKGROUND_RATE;
        }

        if (movingCells > moving.length * GLOBAL_CHANGE) {
            for (int i = 0; i < background.length; i++) {
                background[i] = luma[i];
            }
            held = Collections.emptyList();
            return held;
        }

        List<Region> found = regions(moving, cols, rows, sensitivity.cellsPerRegion);
        if (!found.isEmpty()) {
            held = found;
            heldAtMs = nowMs;
            return found;
        }
        if (!held.isEmpty() && nowMs - heldAtMs > HOLD_MS) {
            held = Collections.emptyList();
        }
        return held;
    }

    private static List<Region> regions(boolean[] moving, int cols, int rows, int minCells) {
        final List<int[]> found = new ArrayList<>(); // cells, minCol, minRow, maxCol, maxRow
        boolean[] seen = new boolean[moving.length];
        int[] stack = new int[moving.length];
        for (int start = 0; start < moving.length; start++) {
            if (!moving[start] || seen[start]) {
                continue;
            }
            int top = 0;
            stack[top++] = start;
            seen[start] = true;
            int cells = 0;
            int minC = cols;
            int minR = rows;
            int maxC = -1;
            int maxR = -1;
            while (top > 0) {
                int cell = stack[--top];
                int c = cell % cols;
                int r = cell / cols;
                cells++;
                minC = Math.min(minC, c);
                maxC = Math.max(maxC, c);
                minR = Math.min(minR, r);
                maxR = Math.max(maxR, r);
                for (int dr = -1; dr <= 1; dr++) {
                    for (int dc = -1; dc <= 1; dc++) {
                        int nc = c + dc;
                        int nr = r + dr;
                        if (nc < 0 || nr < 0 || nc >= cols || nr >= rows) {
                            continue;
                        }
                        int next = nr * cols + nc;
                        if (moving[next] && !seen[next]) {
                            seen[next] = true;
                            stack[top++] = next;
                        }
                    }
                }
            }
            if (cells >= minCells) {
                found.add(new int[]{cells, minC, minR, maxC, maxR});
            }
        }
        Collections.sort(found, new Comparator<int[]>() {
            @Override
            public int compare(int[] a, int[] b) {
                return b[0] - a[0];
            }
        });
        List<Region> result = new ArrayList<>();
        for (int i = 0; i < found.size() && i < MAX_REGIONS; i++) {
            int[] f = found.get(i);
            result.add(new Region(f[1] / (float) cols, f[2] / (float) rows,
                    (f[3] + 1) / (float) cols, (f[4] + 1) / (float) rows));
        }
        return result;
    }
}
