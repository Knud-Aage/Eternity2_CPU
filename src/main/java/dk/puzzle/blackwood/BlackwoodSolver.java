package dk.puzzle.blackwood;

import dk.puzzle.core.PieceLoader;
import dk.puzzle.io.drive.DriveUploader;
import dk.puzzle.io.BucasExporter;
import dk.puzzle.model.PieceInventory;
import dk.puzzle.tools.HoleSolver;
import dk.puzzle.util.PieceUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Faithful port of Blackwood's {@code Program.cs} — table orchestration, the
 * per-attempt chronological-backtracking search, and the outer batch loop.
 * Runs entirely in his own raw colour numbering; see BwUtil/BwPiece.
 */
public class BlackwoodSolver {

    private static final Logger logger = LogManager.getLogger(BlackwoodSolver.class);

    // 2026-08-20 (ab_break9_cap25/cap100 vs ab_break9, all 8h): 25B/50B/100B tied on best (14) and
    // mean/median (~16.9/17) -- no quality difference found, but that 4x range never got anywhere
    // near GPU's persistent-lineage scale (~164 trillion nodes/epoch, 3000x+ beyond 50B), so it
    // doesn't settle whether a much larger cap matters. Overridable so that can actually be tested.
    static final long DEFAULT_NODE_CAP = parseLongEnv("ETERNITY_NODE_CAP", 50_000_000_000L); // matches C# `node_count > 50000000000`
    // 2026-08-19: raised 190 -> 248 to match the C# solver's own Program.cs, which made the same
    // change after 190 produced 389,856 boards (377K of them below 248, averaging 18-19 conflicts
    // vs the 12-conflict record) that flooded OneDrive and that nothing downstream reads -- the
    // conflict tracker's own floor is 248. Keep these two numbers in step (their comment says the
    // same thing back).
    //
    // 2026-09-04: lowered 248 -> 240 for the hints-enabled search specifically, which (post
    // step-34 fix) consistently lands attempts in the 238-246 range without yet clearing 248 --
    // this trades some CPU on HoleSolver's repair pass for visibility into where those attempts
    // actually land, on the assumption most won't beat the existing 13/14-conflict record and
    // therefore won't actually get written to disk (see keepThreshold below), so this isn't
    // expected to reproduce the original flood. This repo only -- deliberately NOT ported to the
    // GPU/C# solvers this time.
    //
    // 2026-11-01: that 240 was a single constant, so it also applied WITHOUT hints, where it costs a 5000-trial HoleSolver run for every
    // depth record from 240 to 247 (found by /code-review). It now follows the mode, see defaultSaveThreshold(): 248 without hints
    // (the value this comment started from), 240 with the four clues.
    private static final int NO_HINTS_SAVE_THRESHOLD = 248;
    private static final int HINTS_SAVE_THRESHOLD = 240;
    // See BlackwoodGpuRunner's alwaysSaveAtOrBelow() (Eternity2_GPU repo) for the full rationale:
    // the save/retention window is normally "within 1 of best-on-disk", which tightens forever as
    // the record improves. This floor keeps results at or below it permanently save-worthy
    // regardless. Mirror any change in the GPU repo's copy of this file and its
    // BlackwoodGpuRunner.java, and in Util.cs's PruneAboveThreshold.
    private static final int ATTEMPTS_PER_WORKER_PER_BATCH = 5;
    // Matches the C# solver's / GPU runner's own trial count for HoleSolver's completion pass.
    private static final int SCORING_TRIALS = 5000;

    // 2026-09-02: runtime switch for the 4 non-center official clues, so both modes can run from
    // one branch instead of maintaining separate "hints"/"no hints" branches. Defaults OFF to
    // match main/master's pre-existing behaviour -- set ETERNITY_NON_CENTER_HINTS=true to enable.
    // The center pin (139) predates this switch and this whole 4-hint feature; it stays
    // unconditional either way, matching what main/master already did before any of this.
    // Deliberately NOT final -- BlackwoodSolverHintPinsTest overrides it for the duration of that
    // test class (System.getenv() can't be overridden from within the same JVM), then restores
    // the default in @AfterAll so it can't leak into other test classes.
    static boolean NON_CENTER_HINTS_ENABLED =
            "true".equalsIgnoreCase(System.getenv("ETERNITY_NON_CENTER_HINTS"));

    /**
     * The official Eternity II clue: piece number, board position (0-indexed), and required
     * rotation. Position and rotation were NOT taken from any public writeup -- they were
     * independently re-derived 2026-09-01.
     * <p><b>2026-09-01 correction:</b> the initial derivation swapped 208 with 181 and 255 with
     * 249 -- each pair's two POSITIONS were correct as a set, but which piece went with which of
     * the two was backwards. Confirmed via bucas's own "Clues" preset, which encodes an explicit
     * {@code board_pieces} piece-number-per-cell list (no colour decoding involved, unlike
     * {@code board_edges}) -- searching it directly for these 5 piece numbers gives their true
     * positions unambiguously. The bug was caught because it made both wrongly-placed pieces
     * nearly unplaceable: GPU search plateaued hard at depth 200 and the CPU/C# ports couldn't get
     * past depth 188 (181's old, wrong cell) in any attempt. Rotations are unaffected by this fix
     * -- they were derived per PIECE, not per position (see the retired EternitySolver.java's
     * {@code exactHintIds}/{@code exactHintRots} arrays, which pair each rotation with a piece
     * number), so relocating a piece to its correct cell keeps its already-derived rotation.
     * Rotation itself was cross-checked two ways when first derived: (1) it was translated by
     * finding a CONSTANT +2 offset between TheSil's colour space and Blackwood's raw one (via
     * {@code BLACKWOOD_TO_THESIL}), holding with zero exceptions across all 4 non-center pieces;
     * (2) as a blind check, the same +2 offset predicts rotation 2 for the center (139) too,
     * exactly matching the `rotations() == 2` filter already live below, which that derivation did
     * not use as an input. A THIRD, independent re-verification of rotation (decoding the "Clues"
     * preset's own board_edges colours) was attempted alongside the position fix above but hit an
     * unresolved colour-scheme mismatch even on the known-good center piece, so it could not
     * confirm or refute rotation -- position is solid, rotation rests on the original two-way
     * check only.
     */
    private record HintPin(int pieceNumber, int row, int col, int rotation) {
    }

    private static final List<HintPin> HINT_PINS = List.of(
            new HintPin(139, 7, 7, 2),   // center
            new HintPin(181, 2, 2, 3),   // 0 deg -- 2026-09-06: was 2 (270 deg), see Eternity2_GPU BlackwoodSolver javadoc
            new HintPin(249, 2, 13, 0),  // 90 deg -- was 3 (0 deg)
            new HintPin(208, 13, 2, 3),  // 0 deg -- was 2 (270 deg)
            new HintPin(255, 13, 13, 3));// 0 deg -- was 2 (270 deg)

    /** The rotation index {@link #HINT_PINS} keeps for a clue piece; the hint tables in prepare() are built from it. */
    private static int pinRotation(int pieceNumber) {
        return HINT_PINS.stream().filter(h -> h.pieceNumber() == pieceNumber).findFirst()
                .orElseThrow(() -> new IllegalStateException("No hint pin for piece " + pieceNumber)).rotation();
    }

    /**
     * Eighteen (piece, cell, rotation) placements proven impossible under the strict-five-clue
     * regime by exhaustive SAT/DRAT certificate: Horvath, "Eighteen Certified Impossible
     * Placements in Eternity II with the Five Official Clues Fixed",
     * github.com/blackencino/eternity-ii-negative-facts, field/certificates/manifest.json.
     * Fields are given exactly as published there: pieceNumber is 1-256, x/yFromTop are 0-based
     * board coordinates from the left/top, orientation is the paper's own 0-3 CCW-from-reference
     * convention (their field/e2_candidate_cnf.py, oriented_edges()).
     * <p>
     * 2026-09-07: ported from Eternity2_GPU's BlackwoodSolver, where this table and its two
     * conversions were verified against all 5 of our own already-corrected official clue
     * placements (HINT_PINS above) -- the paper's own hardcoded HINTS tuples (same file) convert,
     * cell-for-cell and rotation-for-rotation, to exactly our HINT_PINS entry for that piece, for
     * all 5 clues. This repo has no rotated-instance feature, so unlike the GPU repo the gate
     * below only needs to check NON_CENTER_HINTS_ENABLED. This repo also has no GPU table layer
     * (no BwGpuTables here), so unlike Eternity2_GPU this is wired directly into prepare() --
     * BlackwoodSolver.main() below IS the live search, nothing else stands between it and
     * masterPieceLookup.
     */
    private record NegativeFact(int pieceNumber, int x, int yFromTop, int orientation) {
        /** masterPieceLookup's row runs bottom-up (row 15 = top row, see the loop in prepare()). */
        int masterPieceLookupIndex() {
            return (15 - yFromTop) * 16 + x;
        }

        /** Our BwRotatedPiece.rotations() scale is the paper's orientation, negated mod 4. */
        int requiredRotation() {
            return (4 - orientation) % 4;
        }
    }

    private static final List<NegativeFact> NEGATIVE_FACTS = List.of(
            new NegativeFact(122, 1, 14, 1),
            new NegativeFact(149, 3, 14, 1),
            new NegativeFact(212, 3, 14, 0),
            new NegativeFact(124, 14, 14, 2),
            new NegativeFact(149, 14, 12, 2),
            new NegativeFact(212, 14, 12, 1),
            new NegativeFact(124, 14, 3, 3),
            new NegativeFact(131, 3, 1, 1),
            new NegativeFact(161, 3, 1, 1),
            new NegativeFact(177, 3, 1, 3),
            new NegativeFact(192, 3, 1, 1),
            new NegativeFact(244, 3, 1, 0),
            new NegativeFact(250, 3, 1, 3),
            new NegativeFact(112, 12, 1, 0),
            new NegativeFact(198, 12, 1, 3),
            new NegativeFact(236, 12, 1, 1),
            new NegativeFact(131, 14, 1, 1),
            new NegativeFact(161, 14, 1, 1));

    // 2026-08-19: labelled save format, matching the GPU runner and C# solver -- conflicts first
    // in the name so the three engines' output is directly comparable at a glance, and so
    // BwSeedLoader (which already recognizes this exact pattern) can use this port's own best
    // boards as seeds elsewhere.
    private static final Pattern LABELLED_NAME = Pattern.compile("^Errors(\\d+)_Base(\\d+)_.*_RawBoard\\.txt$");
    // 2026-08-19: dedicated links-only log, mirroring BlackwoodGpuRunner's COMPLETED_LINKS_LOG --
    // same reasoning, same format, so both are grep-able the same way.
    private static final Path COMPLETED_LINKS_LOG = Path.of("logs", "java_port_completed_links.log");

    final int saveThreshold; // package-private: read by FlatSearch
    private final Path outputDir;
    private final int numWorkers;
    private final String piecesFilePath;

    private List<BwPiece> boardPieces;
    private BwPiece[] pieceByNumber; // index = pieceNumber, length 257
    private PieceInventory inventory; // HoleSolver's own representation, built once alongside boardPieces
    // Concurrent: evaluateAndMaybeSave can be called from any of numWorkers worker threads at once.
    private final Set<String> savedCompletedBoards = ConcurrentHashMap.newKeySet();

    // Rebuilt by prepare() once per outer batch; read-only for that batch's lifetime.
    // Safe publication relies on all workers being submit()'d only after prepare()
    // fully returns (ExecutorService.submit()'s happens-before guarantee) -- no
    // volatile/synchronized needed, matching how EternitySolver.CpuSearchWorker
    // already relies on the same pattern in this codebase.
    //
    // Package-private (not private): dk.puzzle.blackwood.BwGpuTables (2026-08-02)
    // reuses these directly to flatten into GPU CSR form rather than re-deriving
    // table construction a second time -- the single biggest fidelity-risk
    // reducer for the GPU port, since the kernel then sees exactly the same
    // tables this already-verified CPU port trusts.
    BwRotatedPiece[][] corners;
    BwRotatedPiece[][] leftSides;
    BwRotatedPiece[][] topSides;
    BwRotatedPiece[][] rightSidesWithBreaks;
    BwRotatedPiece[][] rightSidesWithoutBreaks;
    BwRotatedPiece[][] middlesWithBreak;
    BwRotatedPiece[][] middlesNoBreak;
    BwRotatedPiece[][] southStart;
    BwRotatedPiece[][] westStart;
    BwRotatedPiece[][] start; // piece 139, the center clue
    BwRotatedPiece[][] hint208;
    BwRotatedPiece[][] hint255;
    BwRotatedPiece[][] hint181;
    BwRotatedPiece[][] hint249;
    Map<Integer, List<BwUtil.RotatedCandidate>> bottomSidePiecesRotated; // raw, re-sorted every attempt
    BwRotatedPiece[][][] masterPieceLookup;
    int[] boardOrderRow;
    int[] boardOrderCol;
    int[] breakArray;
    int[] heuristicArray;
    FlatSearch.Tables flatTables; // the tables above flattened for FlatSearch, rebuilt with them

    // Verification instrumentation -- see plan's "solve_index==0 edge case" note.
    final AtomicLong exhaustedAtSeedCount = new AtomicLong();

    public BlackwoodSolver() {
        this(defaultSaveThreshold(), defaultOutputDir(), defaultWorkerCount(), "src/main/resources/JBlackwood_Pieces.txt");
    }

    public BlackwoodSolver(int saveThreshold, Path outputDir, int numWorkers, String piecesFilePath) {
        this.saveThreshold = saveThreshold;
        this.outputDir = outputDir;
        this.numWorkers = numWorkers;
        this.piecesFilePath = piecesFilePath;
    }

    private static Path defaultOutputDir() {
        // 2026-08-19: moved off Documents\... -- Documents is OneDrive-redirected by Known Folder
        // Move on this machine (see commit 9286a98, "Move C# board output off OneDrive": 389,856
        // synced files, ~1GB, filled the quota before anyone noticed). UserProfile itself is never
        // touched by KFM, so this stays local -- same convention as the GPU runner's
        // ~/EternitySolutions_GPU and the C# solver's ~/EternitySolutions_CSharpCPU, just with its
        // own suffix so provenance of any given save file is still unambiguous.
        return Path.of(System.getProperty("user.home"), "EternitySolutions_JavaCPU");
    }

    /**
     * The depth from which a depth record is completed with HoleSolver and scored. A method, not a static final field, for the same
     * reason as alwaysSaveAtOrBelow(): NON_CENTER_HINTS_ENABLED is declared further down and tests flip it after class-load.
     */
    static int defaultSaveThreshold() {
        return NON_CENTER_HINTS_ENABLED ? HINTS_SAVE_THRESHOLD : NO_HINTS_SAVE_THRESHOLD;
    }

    private static int defaultWorkerCount() {
        return Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
    }

    long exhaustedAtSeedCount() {
        return exhaustedAtSeedCount.get();
    }

    /** Mirrors Prepare_Pieces_And_Heuristics(). Single-threaded; call before launching a batch of workers. */
    void prepare() throws Exception {
        if (boardPieces == null) {
            boardPieces = BwUtil.getPieces(piecesFilePath);
            pieceByNumber = new BwPiece[257];
            for (BwPiece p : boardPieces) {
                pieceByNumber[p.pieceNumber()] = p;
            }
            // HoleSolver's own representation, needed by evaluateAndMaybeSave's completion pass --
            // separate from Blackwood's raw numbering above, built once since it never changes.
            inventory = new PieceInventory(PieceLoader.loadPieces());
        }

        List<BwPiece> cornerPieces = boardPieces.stream().filter(p -> p.pieceType() == 2).toList();
        List<BwPiece> sidePieces = boardPieces.stream().filter(p -> p.pieceType() == 1).toList();
        // Center (139) is excluded from the general pool unconditionally, matching main/master's
        // pre-existing behaviour. The other 4 are only pulled out when the switch is on --
        // otherwise they must stay available to the general search like any other middle piece.
        Set<Integer> hintPieceNumbers = NON_CENTER_HINTS_ENABLED
                ? HINT_PINS.stream().map(HintPin::pieceNumber).collect(java.util.stream.Collectors.toSet())
                : Set.of(139);
        List<BwPiece> middlePieces = boardPieces.stream().filter(p -> p.pieceType() == 0 && !hintPieceNumbers.contains(p.pieceNumber())).toList();
        java.util.function.Function<Integer, BwPiece> hintPiece = num ->
                boardPieces.stream().filter(p -> p.pieceNumber() == num).findFirst()
                        .orElseThrow(() -> new IllegalStateException("Hint piece " + num + " not found in piece set"));

        // 2026-09-12: mints an INDEPENDENT Random per table below (see freshTableRandom) instead
        // of every table drawing from one shared sequential stream. Measured cause of the
        // double-break A/B's ~15% severe-outlier tail: DOUBLE_BREAK_ENABLED widens topSides /
        // rightSidesWithBreaks / middlesWithBreak (more candidates pass addCandidateIfValid), which
        // shifts how many rand draws THOSE tables consume -- and with one shared stream, that
        // desynced the tie-break jitter of every table built afterward too, including
        // middlesNoBreak (content unaffected by the flag, but fed by the same rand). Confirmed
        // empirically: which seeds struggled changed completely between two otherwise-identical
        // prepare() calls. Still a fresh, unseeded realization every prepare() call overall,
        // matching C#'s lifetime -- only the cross-table coupling is removed.
        Random rand = new Random();

        corners = buildTable(cornerPieces, false, null, freshTableRandom(rand));

        List<BwUtil.RotatedCandidate> sidesNoBreak = new ArrayList<>();
        for (BwPiece p : sidePieces) {
            sidesNoBreak.addAll(BwUtil.getRotatedPieces(p, false));
        }
        List<BwUtil.RotatedCandidate> sidesWithBreak = new ArrayList<>();
        for (BwPiece p : sidePieces) {
            sidesWithBreak.addAll(BwUtil.getRotatedPieces(p, true));
        }

        bottomSidePiecesRotated = BwUtil.groupByLeftBottom(filterRotation(sidesNoBreak, 0)); // raw, unsorted
        leftSides = BwUtil.sortAndFreezeByScore(BwUtil.groupByLeftBottom(filterRotation(sidesNoBreak, 1)), freshTableRandom(rand));
        rightSidesWithoutBreaks = BwUtil.sortAndFreezeByScore(BwUtil.groupByLeftBottom(filterRotation(sidesNoBreak, 3)), freshTableRandom(rand));
        topSides = BwUtil.sortAndFreezeByScore(BwUtil.groupByLeftBottom(filterRotation(sidesWithBreak, 2)), freshTableRandom(rand));
        rightSidesWithBreaks = BwUtil.sortAndFreezeByScore(BwUtil.groupByLeftBottom(filterRotation(sidesWithBreak, 3)), freshTableRandom(rand));

        middlesWithBreak = buildTable(middlePieces, true, null, freshTableRandom(rand));
        middlesNoBreak = buildTable(middlePieces, false, null, freshTableRandom(rand));
        southStart = buildTable(middlePieces, false, rp -> rp.topSide() == 6, freshTableRandom(rand));
        westStart = buildTable(middlePieces, false, rp -> rp.rightSide() == 11, freshTableRandom(rand));
        // The clue rotations are read from HINT_PINS, the one place they are kept. They used to be typed in here a second time
        // (2 for 139, 208, 255 and 181, 3 for 249) and so missed the 2026-09-06 correction of HINT_PINS (3, 3, 3, 0 for 208, 255, 181, 249).
        int rotation139 = pinRotation(139);
        int rotation208 = pinRotation(208);
        int rotation255 = pinRotation(255);
        int rotation181 = pinRotation(181);
        int rotation249 = pinRotation(249);
        start = buildTable(List.of(hintPiece.apply(139)), false, rp -> rp.rotations() == rotation139, freshTableRandom(rand));
        // All four non-center hints get allowBreaks=true (see BwUtil.HINT_BREAK_INDEXES) -- 208
        // and 255 first (2026-09-02), 181 and 249 added 2026-09-04 after 181 turned out to be the
        // ACTUAL fill-step-34 hint (208 is really at step 188, 255 at 247 -- see BwUtil's
        // corrected write-up), and a hard zero-tolerance pin sitting first in fill order is a much
        // better explanation for the population bottlenecking at 34 than anything about 208. Only
        // start (139, the mandatory center) stays a hard pin -- it predates the whole hint feature
        // and has never shown this problem.
        hint208 = buildTable(List.of(hintPiece.apply(208)), true, rp -> rp.rotations() == rotation208, freshTableRandom(rand));
        hint255 = buildTable(List.of(hintPiece.apply(255)), true, rp -> rp.rotations() == rotation255, freshTableRandom(rand));
        hint181 = buildTable(List.of(hintPiece.apply(181)), true, rp -> rp.rotations() == rotation181, freshTableRandom(rand));
        hint249 = buildTable(List.of(hintPiece.apply(249)), true, rp -> rp.rotations() == rotation249, freshTableRandom(rand));

        if (corners[0] == null || corners[0].length == 0) {
            throw new IllegalStateException("corners[0] is empty -- no corner piece qualifies for LeftBottom=0; step-0 seeding would fail.");
        }

        BwUtil.BoardOrder order = BwUtil.getBoardOrder();
        boardOrderRow = order.rows();
        boardOrderCol = order.cols();
        breakArray = BwUtil.getBreakArray(NON_CENTER_HINTS_ENABLED);
        heuristicArray = BwUtil.getHeuristicArray();

        int firstBreakIndex = BwUtil.firstBreakIndex();
        masterPieceLookup = new BwRotatedPiece[256][][];
        for (int i = 0; i < 256; i++) {
            int row = boardOrderRow[i];
            int col = boardOrderCol[i];
            if (row == 15) {
                masterPieceLookup[row * 16 + col] = (col == 15 || col == 0) ? corners : topSides;
            } else if (row == 0) {
                // Deliberately left null -- row 0 handled specially in solvePuzzle() via bottomSides/corners.
            } else if (col == 15) {
                masterPieceLookup[row * 16 + col] = (i < firstBreakIndex) ? rightSidesWithoutBreaks : rightSidesWithBreaks;
            } else if (col == 0) {
                masterPieceLookup[row * 16 + col] = leftSides;
            } else if (row == 7 && col == 7) {
                masterPieceLookup[row * 16 + col] = start;
            } else if (NON_CENTER_HINTS_ENABLED && row == 2 && col == 2) {
                masterPieceLookup[row * 16 + col] = hint181;
            } else if (NON_CENTER_HINTS_ENABLED && row == 2 && col == 13) {
                masterPieceLookup[row * 16 + col] = hint249;
            } else if (NON_CENTER_HINTS_ENABLED && row == 13 && col == 2) {
                masterPieceLookup[row * 16 + col] = hint208;
            } else if (NON_CENTER_HINTS_ENABLED && row == 13 && col == 13) {
                masterPieceLookup[row * 16 + col] = hint255;
            } else if (row == 7 && col == 6) {
                masterPieceLookup[row * 16 + col] = westStart;
            } else if (row == 6 && col == 7) {
                masterPieceLookup[row * 16 + col] = southStart;
            } else {
                masterPieceLookup[row * 16 + col] = (i < firstBreakIndex) ? middlesNoBreak : middlesWithBreak;
            }
        }
        applyNegativeFacts();
        flatTables = new FlatSearch.Tables(this);
    }

    /**
     * Mints an independently-seeded Random for one table's own tie-break jitter, drawing exactly
     * one long from the shared per-batch seed source regardless of how many candidates that table
     * ends up with -- see prepare()'s own comment on why this matters (decouples one table's
     * candidate COUNT, e.g. under DOUBLE_BREAK_ENABLED, from every OTHER table's tie-break order).
     */
    private static Random freshTableRandom(Random seedSource) {
        return new Random(seedSource.nextLong());
    }

    /**
     * Removes the 18 NEGATIVE_FACTS placements from their specific cells only. Several
     * masterPieceLookup entries above are shared BY REFERENCE (middlesNoBreak, middlesWithBreak,
     * etc.) across many cells, so each affected cell gets its own filtered clone here rather than
     * mutating a shared table -- otherwise a fact proven for one cell would wrongly also strip
     * that (piece, rotation) from every other cell reusing the same table object. Safe to call
     * unconditionally here (unlike Eternity2_GPU): this repo has no GPU table layer expecting
     * masterPieceLookup entries to be reference-identical to a fixed set of table objects.
     */
    private void applyNegativeFacts() {
        if (!NON_CENTER_HINTS_ENABLED) {
            return; // the proof assumes all five clues fixed at their official position/rotation
        }
        Map<Integer, List<NegativeFact>> factsByCell = new HashMap<>();
        for (NegativeFact fact : NEGATIVE_FACTS) {
            factsByCell.computeIfAbsent(fact.masterPieceLookupIndex(), k -> new ArrayList<>()).add(fact);
        }
        for (Map.Entry<Integer, List<NegativeFact>> entry : factsByCell.entrySet()) {
            int mplIndex = entry.getKey();
            List<NegativeFact> excluded = entry.getValue();
            BwRotatedPiece[][] original = masterPieceLookup[mplIndex];
            if (original == null) {
                continue;
            }
            BwRotatedPiece[][] filtered = new BwRotatedPiece[original.length][];
            for (int bucket = 0; bucket < original.length; bucket++) {
                BwRotatedPiece[] candidates = original[bucket];
                filtered[bucket] = candidates == null ? null : Arrays.stream(candidates)
                        .filter(c -> excluded.stream().noneMatch(
                                f -> f.pieceNumber() == c.pieceNumber() && f.requiredRotation() == c.rotations()))
                        .toArray(BwRotatedPiece[]::new);
            }
            masterPieceLookup[mplIndex] = filtered;
        }
    }

    private BwRotatedPiece[][] buildTable(List<BwPiece> pieces, boolean allowBreaks, Predicate<BwRotatedPiece> filter, Random rand) {
        List<BwUtil.RotatedCandidate> all = new ArrayList<>();
        for (BwPiece piece : pieces) {
            all.addAll(BwUtil.getRotatedPieces(piece, allowBreaks));
        }
        if (filter != null) {
            all = all.stream().filter(c -> filter.test(c.rotatedPiece())).toList();
        }
        return BwUtil.sortAndFreezeByScore(BwUtil.groupByLeftBottom(all), rand);
    }

    private static List<BwUtil.RotatedCandidate> filterRotation(List<BwUtil.RotatedCandidate> list, int rotation) {
        return list.stream().filter(c -> c.rotatedPiece().rotations() == rotation).toList();
    }

    /**
     * @param lastImprovementNode nodeCount at which maxSolveIndex last increased. Pure
     *   instrumentation for the 2026-08-24 stagnation study: the gap between this and nodeCount is
     *   how long the attempt ran without getting any deeper, which is what a stagnation-based
     *   restart rule would need to be tuned against. Measured before building the rule rather
     *   than guessing a threshold.
     */
    /**
     * @param maxLateGap largest run of nodes that passed with NO depth gain and was then followed by
     *   a gain reaching depth >= {@link #LATE_DEPTH}. This is the number a stagnation-based restart
     *   threshold must exceed: set the threshold below this and the rule would have killed an
     *   attempt during a quiet spell that was, in fact, about to produce a deep improvement.
     *   {@code lastImprovementNode} alone can't show this -- it only measures the tail after the
     *   final gain, not the dry spells between gains.
     */
    public record SolveResult(int maxSolveIndex, BwRotatedPiece[] board, long nodeCount, boolean completed,
                              long lastImprovementNode, long maxLateGap) {
    }

    /** Depth past which an improvement counts as "late" for {@link SolveResult#maxLateGap}. */
    static final int LATE_DEPTH = 240;

    /** Java-only guard: the general row==0,col==0 path would otherwise read board[-1] (see plan's edge-case note). */
    static boolean attemptExhausted(int solveIndex) {
        return solveIndex < 1;
    }

    SolveResult solvePuzzle() {
        return solvePuzzle(DEFAULT_NODE_CAP);
    }

    /** Mirrors SolvePuzzle(). nodeCap is injectable for bounded tests; production uses DEFAULT_NODE_CAP. */
    SolveResult solvePuzzle(long nodeCap) {
        return solvePuzzle(nodeCap, new Random().nextLong());
    }

    /** As {@link #solvePuzzle(long)}, but with an injectable seed -- for a paired/controlled A/B comparison (e.g. TmpDoubleBreakBenchmark) rather than two independently-random runs. */
    SolveResult solvePuzzle(long nodeCap, long seed) {
        return FlatSearch.solve(this, nodeCap, seed);
    }

    /** The original object-table loop, kept unchanged as the reference FlatSearch is checked against (and as the undo). */
    SolveResult solvePuzzleClassic(long nodeCap, long seed) {
        boolean[] pieceUsed = new boolean[257];
        int[] cumulativeHeuristicSideCount = new int[256];
        int[] pieceIndexToTryNext = new int[256];
        int[] cumulativeBreaks = new int[256];
        BwRotatedPiece[] board = new BwRotatedPiece[256];
        Arrays.fill(board, BwRotatedPiece.EMPTY);

        Random rand = new Random(seed);

        BwRotatedPiece[][] bottomSides = BwUtil.sortAndFreezeBottomSides(bottomSidePiecesRotated, rand);

        BwRotatedPiece[] cornerZero = corners[0];
        board[0] = cornerZero[rand.nextInt(cornerZero.length)]; // uniform pick -- see plan text for why this is faithful
        pieceUsed[board[0].pieceNumber()] = true;
        cumulativeBreaks[0] = 0;
        cumulativeHeuristicSideCount[0] = board[0].heuristicSideCount();

        int solveIndex = 1;
        int maxSolveIndex = solveIndex;
        long nodeCount = 0;
        long lastImprovementNode = 0;
        long maxLateGap = 0;

        while (true) {
            nodeCount++;

            if (solveIndex > maxSolveIndex) {
                // Measure the quiet spell BEFORE overwriting lastImprovementNode. Only gains that
                // land deep count: the early climb to ~240 is near-instant and its sub-second gaps
                // would drown out the late-stage dry spells that actually set the threshold.
                if (solveIndex >= LATE_DEPTH) {
                    long gap = nodeCount - lastImprovementNode;
                    if (gap > maxLateGap) maxLateGap = gap;
                }
                maxSolveIndex = solveIndex;
                lastImprovementNode = nodeCount;
                if (maxSolveIndex >= saveThreshold) {
                    evaluateAndMaybeSave(board, maxSolveIndex);
                    if (maxSolveIndex >= 256) {
                        return new SolveResult(maxSolveIndex, board, nodeCount, true, lastImprovementNode, maxLateGap);
                    }
                }
            }

            if (nodeCount > nodeCap) {
                return new SolveResult(maxSolveIndex, board, nodeCount, false, lastImprovementNode, maxLateGap);
            }

            if (attemptExhausted(solveIndex)) {
                exhaustedAtSeedCount.incrementAndGet();
                return new SolveResult(maxSolveIndex, board, nodeCount, false, lastImprovementNode, maxLateGap);
            }

            int row = boardOrderRow[solveIndex];
            int col = boardOrderCol[solveIndex];

            if (board[row * 16 + col].pieceNumber() > 0) {
                pieceUsed[board[row * 16 + col].pieceNumber()] = false;
                board[row * 16 + col] = BwRotatedPiece.EMPTY;
            }

            BwRotatedPiece[] candidates;
            if (row == 0) {
                candidates = (col < 15)
                        ? bottomSides[board[row * 16 + (col - 1)].rightSide() * 23]
                        : corners[board[row * 16 + (col - 1)].rightSide() * 23];
            } else {
                int leftSide = (col == 0) ? 0 : board[row * 16 + (col - 1)].rightSide();
                candidates = masterPieceLookup[row * 16 + col][leftSide * 23 + board[(row - 1) * 16 + col].topSide()];
            }

            boolean foundPiece = false;
            if (candidates != null) {
                int breaksThisTurn = breakArray[solveIndex] - cumulativeBreaks[solveIndex - 1];
                // 2026-09-12: a candidate needing 2 simultaneous breaks is only ever meant to be
                // reachable at BwUtil.DOUBLE_BREAK_STEP itself (see its javadoc) -- but
                // breaksThisTurn is a cumulative ceiling-minus-spent value that can naturally
                // exceed 1 at OTHER steps too, wherever the search has been frugal earlier.
                // Measured directly: without this check, a breakCount==2 candidate got accepted at
                // dozens of unrelated steps (216, 217, 221, ...), hundreds of thousands of times in
                // one attempt -- not the single scoped step the feature's own comment claims. Capping
                // at 1 everywhere else keeps the experiment to the one cell it's meant to change; a
                // no-op when DOUBLE_BREAK_ENABLED is off, since no table ever contains breakCount==2
                // entries in that case (see BwUtil.addCandidateIfValid).
                int effectiveBreakCap = (BwUtil.DOUBLE_BREAK_ENABLED && solveIndex == BwUtil.DOUBLE_BREAK_STEP)
                        ? breaksThisTurn : Math.min(breaksThisTurn, 1);
                int tryIndex = pieceIndexToTryNext[solveIndex];

                for (int i = tryIndex; i < candidates.length; i++) {
                    if (candidates[i].breakCount() > effectiveBreakCap) {
                        break;
                    }

                    if (!pieceUsed[candidates[i].pieceNumber()]) {
                        if (solveIndex <= BwUtil.MAX_HEURISTIC_INDEX) {
                            if ((cumulativeHeuristicSideCount[solveIndex - 1] + candidates[i].heuristicSideCount())
                                    < heuristicArray[solveIndex]) {
                                break; // abandons the WHOLE scan for this solveIndex, not just this candidate
                            }
                        }

                        foundPiece = true;
                        BwRotatedPiece piece = candidates[i];
                        board[row * 16 + col] = piece;
                        pieceUsed[piece.pieceNumber()] = true;
                        cumulativeBreaks[solveIndex] = cumulativeBreaks[solveIndex - 1] + piece.breakCount();
                        cumulativeHeuristicSideCount[solveIndex] = cumulativeHeuristicSideCount[solveIndex - 1] + piece.heuristicSideCount();
                        pieceIndexToTryNext[solveIndex] = i + 1;
                        solveIndex++;
                        break;
                    }
                }
            }

            if (!foundPiece) {
                pieceIndexToTryNext[solveIndex] = 0;
                solveIndex--;
            }
        }
    }

    /**
     * Completes the board via HoleSolver, and saves it labelled with its real conflict count --
     * matching the GPU runner's own evaluateAndMaybeSave and the C# solver's TryLabelWithConflictCount,
     * so all three engines' output is directly comparable and equally disk-disciplined. Only keeps
     * boards within 1 conflict of whatever is already the best on disk (see pruneAboveThreshold) --
     * without this gate, this path reproduces exactly the flood that moved the output off OneDrive
     * in the first place, just with fancier filenames.
     */
    void evaluateAndMaybeSave(BwRotatedPiece[] board, int maxSolveIndex) {
        try {
            String boardString = BwUtil.buildBoardString(board, pieceByNumber);
            String link = boardString.substring(boardString.lastIndexOf("https://"));

            int[] decoded = HoleSolver.decodeBoardAuto(link, inventory, false);
            HoleSolver.ConflictSolveResult result = HoleSolver.solveConflicts(decoded, inventory, false, SCORING_TRIALS);
            int[] completed = result.bestBoard();
            int conflicts = countConflicts(completed);

            // 2026-08-28: see BlackwoodGpuRunner's identical comment -- measures how often
            // HoleSolver's exact MRV completion clears every region vs. falling back to MCV
            // heuristic repair, and (via budgetExhausted) whether that's an inconclusive
            // budget timeout or a proven dead end, to decide whether an adaptive-rewind tail
            // is worth building.
            boolean exact = result.repairedBoard() == null;
            boolean budgetExhausted = result.anyRegionBudgetExhausted();
            int bestOnDisk = bestConflictsOnDisk(outputDir);
            int keepThreshold = (bestOnDisk == Integer.MAX_VALUE)
                    ? Integer.MAX_VALUE : Math.max(alwaysSaveAtOrBelow(), bestOnDisk + 1);
            if (conflicts > keepThreshold) {
                logger.info("Depth record at {} pieces completed to {} conflicts -- not within 1 of best-on-disk ({}), not saving, exact={}, budgetExhausted={}",
                        maxSolveIndex, conflicts, bestOnDisk, exact, budgetExhausted);
                return;
            }

            String completedLink = BucasExporter.exportBoard(completed);
            String timeId = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss_SSS"));
            String prefix = "Errors" + conflicts + "_Base" + maxSolveIndex + "_" + timeId;
            boolean fresh = claimAndWrite(savedCompletedBoards, completedLink, () -> {
                Files.createDirectories(outputDir);
                HoleSolver.writePhysicalLayoutFile(outputDir.resolve(prefix + "_physical_layout.txt").toString(),
                        inventory, result.finalBoard(), result.repairedBoard());
                HoleSolver.writeRawBoardFile(outputDir.resolve(prefix + "_RawBoard.txt").toString(), inventory, completed);
                // Third sibling, in Blackwood's own piece numbering -- what BwSeedLoader can actually
                // read as a future seed, same rationale as the GPU runner's own baseboard file.
                Files.writeString(outputDir.resolve(prefix + "_baseboard.txt"), boardString);
            });
            if (!fresh) {
                logger.debug("Completed board at {} conflicts already saved, skipping duplicate", conflicts);
                return;
            }
            logger.info("Saved new personal best [depth-record]: {} pieces, {} conflicts -> {}, exact={}, budgetExhausted={}", maxSolveIndex, conflicts, prefix, exact, budgetExhausted);
            appendCompletedLink(prefix, conflicts, maxSolveIndex, completedLink);
            DriveUploader.uploadRecord(prefix, conflicts, completedLink, "Java-CPU");

            pruneAboveThreshold(outputDir, conflicts);
        } catch (Exception e) {
            logger.error("Failed to evaluate/save board at solveIndex={}", maxSolveIndex, e);
        }
    }

    /**
     * Appends one line to {@link #COMPLETED_LINKS_LOG}. Best-effort: a failure here must never
     * affect the save that already succeeded. Direct file write, not a log4j appender -- same
     * reasoning as the GPU runner's own appendCompletedLink.
     */
    private static void appendCompletedLink(String prefix, int conflicts, int depth, String link) {
        try {
            Files.createDirectories(COMPLETED_LINKS_LOG.getParent());
            String timestamp = java.time.LocalDateTime.now()
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            String line = String.format("%s  conflicts=%-3d depth=%-3d  %s_RawBoard.txt  %s%n",
                    timestamp, conflicts, depth, prefix, link);
            Files.writeString(COMPLETED_LINKS_LOG, line, java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            logger.warn("Could not append to {}", COMPLETED_LINKS_LOG, e);
        }
    }

    /** The writes of one board's files; see {@link #claimAndWrite}. */
    @FunctionalInterface
    interface BoardWrite {
        void run() throws IOException;
    }

    /**
     * Marks {@code link} as saved in {@code saved} and runs {@code write}; returns false, writing nothing, when the board was marked before.
     * The mark is taken first, and atomically, because several workers can reach the same board at once and only one of them may write it.
     * It is given back when {@code write} fails (the failure is passed on): a board whose files never reached the disk must not stay
     * remembered as saved, or finding it again would be skipped as a duplicate.
     */
    static boolean claimAndWrite(Set<String> saved, String link, BoardWrite write) throws IOException {
        if (!saved.add(link)) return false;
        boolean written = false;
        try {
            write.run();
            written = true;
        } finally {
            if (!written) saved.remove(link);
        }
        return true;
    }

    private static int parseIntEnv(String name, int defaultValue) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) return defaultValue;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            System.err.println("Ignoring invalid " + name + "=" + v + ", using default " + defaultValue);
            return defaultValue;
        }
    }

    // 2026-09-06: the permanently-save-worthy floor now depends on which regime is running -- see
    // BlackwoodGpuRunner's alwaysSaveAtOrBelow() for the full rationale (13 for no-hints since
    // 2026-10-20, it was 12; 18 for the five-clue regime). A method, not a static final field: NON_CENTER_HINTS_ENABLED is
    // deliberately mutable (tests flip it after class-load), and it's declared AFTER this point in
    // the file, so a field initializer here would read its default (false) at class-init time
    // instead of the real value -- reading it inside a method sidesteps that entirely.
    private static int alwaysSaveAtOrBelow() {
        return parseIntEnv("ETERNITY_SAVE_FLOOR", NON_CENTER_HINTS_ENABLED ? 18 : 13);
    }

    private static long parseLongEnv(String name, long defaultValue) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) return defaultValue;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            System.err.println("Ignoring invalid " + name + "=" + v + ", using default " + defaultValue);
            return defaultValue;
        }
    }

    /**
     * Edge conflicts among all 256 cells of a hole-filled board: inner mismatches plus frame edges that are not grey. This is the
     * label of a saved board (ErrorsNN_...); counting only the inner edges let hole-filling trade a frame violation for an inner
     * gain and still save the board under the lower label. Eternity2_GPU's BlackwoodSolver has the same method (its runner uses it).
     */
    static int countConflicts(int[] board) {
        int conflicts = 0;
        for (int r = 0; r < 16; r++) {
            for (int c = 0; c < 16; c++) {
                int i = r * 16 + c;
                if (c < 15 && PieceUtils.getEast(board[i]) != PieceUtils.getWest(board[i + 1])) conflicts++;
                if (r < 15 && PieceUtils.getSouth(board[i]) != PieceUtils.getNorth(board[i + 16])) conflicts++;
                if (r == 0 && PieceUtils.getNorth(board[i]) != PieceUtils.BORDER_COLOR) conflicts++;
                if (r == 15 && PieceUtils.getSouth(board[i]) != PieceUtils.BORDER_COLOR) conflicts++;
                if (c == 0 && PieceUtils.getWest(board[i]) != PieceUtils.BORDER_COLOR) conflicts++;
                if (c == 15 && PieceUtils.getEast(board[i]) != PieceUtils.BORDER_COLOR) conflicts++;
            }
        }
        return conflicts;
    }

    static int bestConflictsOnDisk(Path outputDir) {
        int best = Integer.MAX_VALUE;
        if (!Files.isDirectory(outputDir)) return best;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(outputDir, "Errors*_RawBoard.txt")) {
            for (Path p : stream) {
                Matcher m = LABELLED_NAME.matcher(p.getFileName().toString());
                if (m.matches()) best = Math.min(best, Integer.parseInt(m.group(1)));
            }
        } catch (IOException e) {
            logger.warn("Could not scan {} for best-on-disk conflicts", outputDir, e);
        }
        return best;
    }

    /** Keeps only boards within 1 conflict of the best currently on disk -- mirrors the GPU runner's own policy. */
    static void pruneAboveThreshold(Path outputDir, int justSavedConflicts) {
        try {
            Map<Path, Integer> conflictsByFile = new HashMap<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(outputDir, "Errors*_RawBoard.txt")) {
                for (Path p : stream) {
                    Matcher m = LABELLED_NAME.matcher(p.getFileName().toString());
                    if (m.matches()) conflictsByFile.put(p, Integer.parseInt(m.group(1)));
                }
            }
            if (conflictsByFile.isEmpty()) return;

            int minOnDisk = conflictsByFile.values().stream().mapToInt(Integer::intValue).min().orElse(0);
            int keepThreshold = Math.max(alwaysSaveAtOrBelow(), minOnDisk + 1);
            for (Map.Entry<Path, Integer> entry : conflictsByFile.entrySet()) {
                if (entry.getValue() <= keepThreshold) continue;
                Path rawBoardFile = entry.getKey();
                String name = rawBoardFile.getFileName().toString();
                String prefix = name.substring(0, name.length() - "_RawBoard.txt".length());
                Path layoutFile = rawBoardFile.resolveSibling(prefix + "_physical_layout.txt");
                Path baseboardFile = rawBoardFile.resolveSibling(prefix + "_baseboard.txt");
                Files.deleteIfExists(rawBoardFile);
                Files.deleteIfExists(layoutFile);
                Files.deleteIfExists(baseboardFile);
            }
        } catch (IOException e) {
            logger.warn("Retention cleanup failed in {}", outputDir, e);
        }
    }

    /** Mirrors Main()'s outer while(true) + Parallel.For. */
    public void run() {
        while (true) {
            try {
                prepare();
            } catch (Exception e) {
                logger.error("prepare() failed", e);
                return;
            }
            logger.info("Tables rebuilt; {} attempts queued across {} workers. breakIndexesAllowed={}",
                    numWorkers * ATTEMPTS_PER_WORKER_PER_BATCH, numWorkers,
                    Arrays.toString(BwUtil.BREAK_INDEXES_ALLOWED));

            // 2026-08-24: shared work queue rather than a fixed slice of attempts per worker.
            //
            // The old shape was `for each of numWorkers: submit(() -> do exactly N attempts)`, which
            // puts a barrier at the end of every batch: a worker that finishes its N early has
            // nothing left to do and idles until the SLOWEST worker finishes its Nth. Attempt
            // durations vary a lot (they all retire ~50B nodes, but not at the same rate), so that
            // tail is not small. Measured over 8 complete batches in logs/java_port.log: mean 11.5%
            // of all worker-time idle, and growing -- pool 7 wasted 4.2% with a 13-minute tail,
            // pool 14 wasted 16.0% with a 2.6-HOUR tail.
            //
            // Same total attempts per batch and the same table-rebuild cadence; the only change is
            // that a free worker pulls the next attempt instead of waiting. The batch still ends
            // when all attempts are done, so tables are never rebuilt under a running search
            // (which would invalidate the candidate tables a worker is mid-way through reading).
            int attemptsThisBatch = numWorkers * ATTEMPTS_PER_WORKER_PER_BATCH;
            ExecutorService executor = Executors.newFixedThreadPool(numWorkers);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < attemptsThisBatch; i++) {
                futures.add(executor.submit(() -> {
                    SolveResult r = solvePuzzle();
                    // stagnationNodes = how far this attempt ran after its LAST depth gain.
                    // Kept from the 2026-08-24 stagnation study: measured, found not actionable
                    // (deep gains follow LONG quiet spells), retained because it costs nothing --
                    // period-over-period throughput was unchanged with it enabled.
                    logger.info("Attempt done: maxSolveIndex={} nodeCount={} completed={} lastImprovementNode={} stagnationNodes={} maxLateGap={}",
                            r.maxSolveIndex(), r.nodeCount(), r.completed(),
                            r.lastImprovementNode(), r.nodeCount() - r.lastImprovementNode(), r.maxLateGap());
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception e) {
                    logger.error("Attempt failed", e);
                }
            }
            executor.shutdown();
            logger.info("Batch complete ({} attempts). exhaustedAtSeedCount so far = {}",
                    attemptsThisBatch, exhaustedAtSeedCount());
        }
    }

    public static void main(String[] args) {
        new BlackwoodSolver().run();
    }
}
