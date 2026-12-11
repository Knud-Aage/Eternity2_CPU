package dk.puzzle.blackwood;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Random;

/**
 * The same search as {@link BlackwoodSolver#solvePuzzleClassic(long, long)}, with the same order of every step,
 * on flat int tables instead of arrays of {@link BwRotatedPiece} objects -- the Java counterpart of the C#
 * solver's FlatSearch.cs (Dec 2026). The classic loop follows a pointer to a separate heap object for every
 * candidate it looks at; here a candidate is one int, and each bucket is a run of ints in one array.
 *
 * <p>Packed candidate: bits 0-7 piece number - 1, 8-12 top colour, 13-21 right colour * 23, 22-24 heuristic
 * sides, 25-31 breaks. Every bucket ends with {@link #END} (breaks = 127): that is above any break cap, so
 * the scan's existing "too many breaks" stop also ends the bucket and no length check is needed.
 */
final class FlatSearch {

    static final int END = 127 << 25;
    /** State slot for "outside the board": always holds 0, i.e. the grey edge colour, like an empty cell. */
    private static final int OUTSIDE = 256;

    private FlatSearch() {
    }

    /** One candidate table (529 buckets) flattened. */
    static final class FlatTable {
        final int[] bucketStart = new int[529]; // key -> index of the bucket's first candidate in data
        final int[] data;
        final BwRotatedPiece[] original;        // same index as data; only read to rebuild a board

        FlatTable(BwRotatedPiece[][] table) {
            int n = 0;
            for (BwRotatedPiece[] bucket : table) {
                n += (bucket == null ? 0 : bucket.length) + 1;
            }
            data = new int[n];
            original = new BwRotatedPiece[n];
            int at = 0;
            for (int key = 0; key < 529; key++) {
                bucketStart[key] = at;
                BwRotatedPiece[] bucket = table[key];
                if (bucket != null) {
                    for (BwRotatedPiece p : bucket) {
                        original[at] = p;
                        data[at++] = pack(p);
                    }
                }
                data[at++] = END;
            }
        }
    }

    static int pack(BwRotatedPiece p) {
        if (p.pieceNumber() < 1 || p.pieceNumber() > 256 || p.topSide() < 0 || p.topSide() > 22
                || p.rightSide() < 0 || p.rightSide() > 22 || p.heuristicSideCount() < 0 || p.heuristicSideCount() > 7
                || p.breakCount() < 0 || p.breakCount() > 126) {
            throw new IllegalStateException("candidate does not fit the packed layout: " + p);
        }
        return (p.pieceNumber() - 1) | p.topSide() << 8 | (p.rightSide() * 23) << 13
                | p.heuristicSideCount() << 22 | p.breakCount() << 25;
    }

    /** The fixed tables of one prepare() batch, flattened once and shared read-only by all workers. */
    static final class Tables {
        final FlatTable[] tableForStep = new FlatTable[256]; // null for row 0 (bottom sides, rebuilt per attempt) except its corner
        final FlatTable corners;
        final int[] leftStep = new int[256];                 // step of the left neighbour, OUTSIDE in column 0
        final int[] belowStep = new int[256];                // step of the neighbour below, OUTSIDE in row 0
        final int[] minHeuristicBase = new int[256];         // heuristicArray[s], or "never stops" past MAX_HEURISTIC_INDEX

        Tables(BlackwoodSolver s) {
            Map<BwRotatedPiece[][], FlatTable> seen = new IdentityHashMap<>();
            corners = seen.computeIfAbsent(s.corners, FlatTable::new);
            int[] stepAt = new int[256];
            for (int i = 0; i < 256; i++) {
                stepAt[s.boardOrderRow[i] * 16 + s.boardOrderCol[i]] = i;
            }
            for (int i = 0; i < 256; i++) {
                int row = s.boardOrderRow[i];
                int col = s.boardOrderCol[i];
                if (row == 0) {
                    tableForStep[i] = (col == 15 || col == 0) ? corners : null;
                } else {
                    tableForStep[i] = seen.computeIfAbsent(s.masterPieceLookup[row * 16 + col], FlatTable::new);
                }
                leftStep[i] = col == 0 ? OUTSIDE : stepAt[row * 16 + col - 1];
                belowStep[i] = row == 0 ? OUTSIDE : stepAt[(row - 1) * 16 + col];
                minHeuristicBase[i] = i <= BwUtil.MAX_HEURISTIC_INDEX ? s.heuristicArray[i] : Integer.MIN_VALUE;
            }
        }
    }

    /** Same contract as solvePuzzleClassic(nodeCap, seed), same random draws, same result. */
    static BlackwoodSolver.SolveResult solve(BlackwoodSolver solver, long nodeCap, long seed) {
        Tables t = solver.flatTables;
        Random rand = new Random(seed);

        // Per attempt, exactly as the classic loop: bottom sides re-sorted with this attempt's random stream.
        FlatTable bottom = new FlatTable(BwUtil.sortAndFreezeBottomSides(solver.bottomSidePiecesRotated, rand));

        int[][] data = new int[256][];
        int[][] bucketStart = new int[256][];
        BwRotatedPiece[][] original = new BwRotatedPiece[256][];
        for (int i = 0; i < 256; i++) {
            FlatTable ft = t.tableForStep[i] != null ? t.tableForStep[i] : bottom;
            data[i] = ft.data;
            bucketStart[i] = ft.bucketStart;
            original[i] = ft.original;
        }
        int[] leftStep = t.leftStep;
        int[] belowStep = t.belowStep;
        int[] minHeuristicBase = t.minHeuristicBase;
        int[] breakArray = solver.breakArray;
        int saveThreshold = solver.saveThreshold;
        boolean doubleBreak = BwUtil.DOUBLE_BREAK_ENABLED;

        boolean[] pieceUsed = new boolean[257];
        int[] word = new int[257];      // packed candidate placed at each step, 0 when empty; [OUTSIDE] stays 0
        int[] piece = new int[256];     // piece number placed at each step, 0 when empty
        int[] placedAt = new int[256];  // index in that step's data of the placed candidate
        int[] next = new int[256];      // index in data of the next candidate to try, -1 = start of the bucket
        int[] cumulativeBreaks = new int[256];
        int[] cumulativeHeuristic = new int[256];
        Arrays.fill(next, -1);

        // Step 0: the same uniform corner pick from corners[0] as the classic loop.
        BwRotatedPiece[] cornerZero = solver.corners[0];
        int k = rand.nextInt(cornerZero.length);
        placedAt[0] = t.corners.bucketStart[0] + k;
        word[0] = t.corners.data[placedAt[0]];
        piece[0] = cornerZero[k].pieceNumber();
        pieceUsed[piece[0]] = true;
        cumulativeBreaks[0] = 0;
        cumulativeHeuristic[0] = cornerZero[k].heuristicSideCount();

        int solveIndex = 1;
        int maxSolveIndex = solveIndex;
        long nodeCount = 0;
        long lastImprovementNode = 0;
        long maxLateGap = 0;

        while (true) {
            nodeCount++;

            if (solveIndex > maxSolveIndex) {
                if (solveIndex >= BlackwoodSolver.LATE_DEPTH) {
                    long gap = nodeCount - lastImprovementNode;
                    if (gap > maxLateGap) maxLateGap = gap;
                }
                maxSolveIndex = solveIndex;
                lastImprovementNode = nodeCount;
                if (maxSolveIndex >= saveThreshold) {
                    solver.evaluateAndMaybeSave(board(solver, piece, placedAt, original), maxSolveIndex);
                    if (maxSolveIndex >= 256) {
                        return new BlackwoodSolver.SolveResult(maxSolveIndex, board(solver, piece, placedAt, original),
                                nodeCount, true, lastImprovementNode, maxLateGap);
                    }
                }
            }

            if (nodeCount > nodeCap) {
                return new BlackwoodSolver.SolveResult(maxSolveIndex, board(solver, piece, placedAt, original),
                        nodeCount, false, lastImprovementNode, maxLateGap);
            }

            if (BlackwoodSolver.attemptExhausted(solveIndex)) {
                solver.exhaustedAtSeedCount.incrementAndGet();
                return new BlackwoodSolver.SolveResult(maxSolveIndex, board(solver, piece, placedAt, original),
                        nodeCount, false, lastImprovementNode, maxLateGap);
            }

            int s = solveIndex;
            if (piece[s] != 0) {
                pieceUsed[piece[s]] = false;
                piece[s] = 0;
                word[s] = 0;
            }

            int i = next[s];
            if (i < 0) {
                int key = ((word[leftStep[s]] >>> 13) & 511) + ((word[belowStep[s]] >>> 8) & 31);
                i = bucketStart[s][key];
            }
            int[] d = data[s];
            int breaksThisTurn = breakArray[s] - cumulativeBreaks[s - 1];
            int breakCap = (doubleBreak && s == BwUtil.DOUBLE_BREAK_STEP) ? breaksThisTurn : Math.min(breaksThisTurn, 1);
            int minHeuristic = minHeuristicBase[s] == Integer.MIN_VALUE
                    ? Integer.MIN_VALUE : minHeuristicBase[s] - cumulativeHeuristic[s - 1];

            boolean foundPiece = false;
            for (; ; i++) {
                int c = d[i];
                if ((c >>> 25) > breakCap) {
                    break; // too many breaks, or the END of the bucket
                }
                int p = (c & 255) + 1;
                if (!pieceUsed[p]) {
                    if (((c >>> 22) & 7) < minHeuristic) {
                        break; // abandons the WHOLE scan for this step, as in the classic loop
                    }
                    foundPiece = true;
                    piece[s] = p;
                    word[s] = c;
                    placedAt[s] = i;
                    pieceUsed[p] = true;
                    cumulativeBreaks[s] = cumulativeBreaks[s - 1] + (c >>> 25);
                    cumulativeHeuristic[s] = cumulativeHeuristic[s - 1] + ((c >>> 22) & 7);
                    next[s] = i + 1;
                    solveIndex++;
                    break;
                }
            }

            if (!foundPiece) {
                next[s] = -1;
                solveIndex--;
            }
        }
    }

    /** The board as the classic loop holds it: placed pieces in their cells, EMPTY elsewhere. */
    private static BwRotatedPiece[] board(BlackwoodSolver solver, int[] piece, int[] placedAt, BwRotatedPiece[][] original) {
        BwRotatedPiece[] board = new BwRotatedPiece[256];
        Arrays.fill(board, BwRotatedPiece.EMPTY);
        for (int s = 0; s < 256; s++) {
            if (piece[s] != 0) {
                board[solver.boardOrderRow[s] * 16 + solver.boardOrderCol[s]] = original[s][placedAt[s]];
            }
        }
        return board;
    }
}
