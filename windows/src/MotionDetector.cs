using System;
using System.Collections.Generic;

namespace BZView.Viewer
{
    /// <summary>How easily motion is flagged.</summary>
    internal enum MotionLevel
    {
        Off = 0,
        Low = 1,
        Medium = 2,
        High = 3
    }

    /// <summary>A moving area, as fractions (0..1) of the picture width and height.</summary>
    internal sealed class MotionRegion
    {
        public readonly float Left;
        public readonly float Top;
        public readonly float Right;
        public readonly float Bottom;

        public MotionRegion(float left, float top, float right, float bottom)
        {
            Left = left;
            Top = top;
            Right = right;
            Bottom = bottom;
        }
    }

    /// <summary>
    /// Finds moving areas in the live picture. Each frame, reduced to a small grayscale grid, is
    /// compared with a quickly adapting background; grid cells that changed enough are joined into
    /// regions. Runs on the viewer only; the camera knows nothing about it. Same algorithm as the
    /// Android viewer.
    /// </summary>
    internal sealed class MotionDetector
    {
        private const int Cell = 4;
        private const float BackgroundRate = 0.35f;
        private const float GlobalChange = 0.55f;
        private const int MaxRegions = 6;
        private const long HoldMs = 500;
        private static readonly List<MotionRegion> None = new List<MotionRegion>();

        private float[] background;
        private int width;
        private int height;
        private List<MotionRegion> held = None;
        private long heldAtMs;

        public void Reset()
        {
            background = null;
            held = None;
        }

        /// <param name="luma">Brightness of every pixel (0..255), row by row.</param>
        /// <param name="nowMs">A monotonic clock in milliseconds.</param>
        public List<MotionRegion> Detect(int[] luma, int w, int h, MotionLevel level, long nowMs)
        {
            int pixelDelta;
            int pixelsPerCell;
            int cellsPerRegion;
            switch (level)
            {
                case MotionLevel.Low:
                    pixelDelta = 40; pixelsPerCell = 8; cellsPerRegion = 5;
                    break;
                case MotionLevel.High:
                    pixelDelta = 18; pixelsPerCell = 4; cellsPerRegion = 2;
                    break;
                default:
                    pixelDelta = 26; pixelsPerCell = 5; cellsPerRegion = 3;
                    break;
            }

            if (background == null || w != width || h != height)
            {
                width = w;
                height = h;
                background = new float[w * h];
                for (int i = 0; i < background.Length; i++)
                {
                    background[i] = luma[i];
                }
                held = None;
                return held;
            }

            int cols = w / Cell;
            int rows = h / Cell;
            int[] changed = new int[cols * rows];
            for (int y = 0; y < rows * Cell; y++)
            {
                int rowStart = y * w;
                int cellRow = (y / Cell) * cols;
                for (int x = 0; x < cols * Cell; x++)
                {
                    float diff = luma[rowStart + x] - background[rowStart + x];
                    if (diff >= pixelDelta || diff <= -pixelDelta)
                    {
                        changed[cellRow + x / Cell]++;
                    }
                }
            }
            bool[] moving = new bool[cols * rows];
            int movingCells = 0;
            for (int i = 0; i < moving.Length; i++)
            {
                if (changed[i] >= pixelsPerCell)
                {
                    moving[i] = true;
                    movingCells++;
                }
            }

            for (int i = 0; i < background.Length; i++)
            {
                background[i] += (luma[i] - background[i]) * BackgroundRate;
            }

            if (movingCells > moving.Length * GlobalChange)
            {
                for (int i = 0; i < background.Length; i++)
                {
                    background[i] = luma[i];
                }
                held = None;
                return held;
            }

            List<MotionRegion> found = Regions(moving, cols, rows, cellsPerRegion);
            if (found.Count > 0)
            {
                held = found;
                heldAtMs = nowMs;
                return found;
            }
            if (held.Count > 0 && nowMs - heldAtMs > HoldMs)
            {
                held = None;
            }
            return held;
        }

        private static List<MotionRegion> Regions(bool[] moving, int cols, int rows, int minCells)
        {
            List<int[]> found = new List<int[]>(); // cells, minCol, minRow, maxCol, maxRow
            bool[] seen = new bool[moving.Length];
            int[] stack = new int[moving.Length];
            for (int start = 0; start < moving.Length; start++)
            {
                if (!moving[start] || seen[start])
                {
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
                while (top > 0)
                {
                    int cell = stack[--top];
                    int c = cell % cols;
                    int r = cell / cols;
                    cells++;
                    minC = Math.Min(minC, c);
                    maxC = Math.Max(maxC, c);
                    minR = Math.Min(minR, r);
                    maxR = Math.Max(maxR, r);
                    for (int dr = -1; dr <= 1; dr++)
                    {
                        for (int dc = -1; dc <= 1; dc++)
                        {
                            int nc = c + dc;
                            int nr = r + dr;
                            if (nc < 0 || nr < 0 || nc >= cols || nr >= rows)
                            {
                                continue;
                            }
                            int next = nr * cols + nc;
                            if (moving[next] && !seen[next])
                            {
                                seen[next] = true;
                                stack[top++] = next;
                            }
                        }
                    }
                }
                if (cells >= minCells)
                {
                    found.Add(new int[] { cells, minC, minR, maxC, maxR });
                }
            }
            found.Sort(delegate(int[] a, int[] b) { return b[0] - a[0]; });
            List<MotionRegion> result = new List<MotionRegion>();
            for (int i = 0; i < found.Count && i < MaxRegions; i++)
            {
                int[] f = found[i];
                result.Add(new MotionRegion(f[1] / (float)cols, f[2] / (float)rows,
                    (f[3] + 1) / (float)cols, (f[4] + 1) / (float)rows));
            }
            return result;
        }
    }
}
