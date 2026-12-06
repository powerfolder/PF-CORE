/*
 * Copyright 2004 - 2024 Christian Sprajc. All rights reserved.
 * Copyright 2024 - 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
 *
 * This file is part of PowerFolder.
 *
 * PowerFolder is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation.
 *
 * PowerFolder is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with PowerFolder. If not, see <http://www.gnu.org/licenses/>.
 */

package de.dal33t.powerfolder.search;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.DocumentType;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.PFComponent;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.ScanResult;
import de.dal33t.powerfolder.disk.dao.FileInfoCriteria;
import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.util.Reject;
import de.dal33t.powerfolder.util.StringUtils;
import de.dal33t.powerfolder.util.Waiter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.*;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.Terms;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.search.*;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.LockObtainFailedException;
import org.apache.lucene.store.NIOFSDirectory;
import org.apache.lucene.util.BytesRef;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.xml.sax.SAXException;

import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultStyledDocument;
import javax.swing.text.rtf.RTFEditorKit;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-folder Lucene index manager with asynchronous background indexing.
 * <p>
 * All indexing is non-blocking: callers add {@link FileInfo} objects to a queue, and a single
 * background worker processes them. Workers run on a dedicated bounded thread pool
 * ({@code IOProvider.startIndexing()}) so that concurrent indexing across all folders is capped,
 * preventing CPU/IO saturation during startup. PFS-5311.
 * <p>
 * Searches are synchronous and run against the latest committed state.
 */
public class LuceneIndexManager extends PFComponent {

    private static final String META_FILE_NAME = ".index_meta";

    /** The full-text content field. */
    private static final String CONTENT_FIELD = "content";

    /**
     * What a keyword search looks at: what a file is called, where it sits, what it says, and what it was
     * tagged or titled with.
     *
     * PFS-5653: who wrote a file is deliberately not part of this. The accounts of a server usually share
     * a mail domain, so a keyword that also sits in their usernames used to answer with every file those
     * accounts had ever touched - the editor is asked for with "modifiedby:" instead, see
     * {@link #EDITOR_FIELDS}.
     */
    private static final String[] SEARCH_FIELDS =
            {"fileName", "relativeName", CONTENT_FIELD, "extensionExact", "tags", "docTitle"};

    /**
     * PFS-5653: what a name search looks at - the file name and the title a document carries in its own
     * metadata, so a PDF titled "Annual Report" answers a search for that name.
     */
    private static final String[] NAME_FIELDS = {"fileName", "docTitle"};

    /**
     * PFS-5653: who a "changed by" search looks at - whoever last wrote the file, and the author the
     * document names itself.
     */
    private static final String[] EDITOR_FIELDS =
            {"modifiedByDisplayName", "modifiedByUsername", "modifiedByDeviceName", "docAuthor"};

    /** PFS-5653: who a "device:" search looks at - the name of the device a file was last written on. */
    private static final String[] DEVICE_FIELDS = {"modifiedByDeviceName"};

    /**
     * The fields a QUOTED phrase is searched in. The tags are among them: a tag is written as a phrase
     * ("Hello Tag 2") and putting it in quotes is the obvious way to ask for exactly it - which found
     * nothing at all while the tag field stood outside this list.
     */
    private static final String[] PHRASE_FIELDS =
            {"fileName", "relativeName", CONTENT_FIELD, "tags"};

    private static final Pattern PHRASE_PATTERN = Pattern.compile("\"([^\"]+)\"");

    /**
     * PFC-3635: the analyzer a search word is cut with - the same kind the index used, so a word reaches the
     * index in the very terms it holds. "Faktura-2026" is stored as "faktura" and "2026" because the
     * tokenizer ends a word at a hyphen; a query that kept the hyphen asked for a term no file has. Static
     * because the query builders are, and thread-safe.
     */
    private static final StandardAnalyzer QUERY_ANALYZER = new StandardAnalyzer();

    /**
     * PFS-5653: upper bound of distinct terms {@link #suggestTerms(String, String)} reads per field. Only
     * the most frequent handful is ever shown, so this merely keeps a keystroke bounded on large indexes.
     */
    private static final int SUGGEST_MAX_TERMS = 200;

    /**
     * PFS-5865: the longest term written to the index. Lucene's limit is 32766 BYTES; at four bytes per
     * character, the worst UTF-8 can do, this stays under it whatever the text is made of.
     */
    private static final int MAX_TERM_CHARS = 8000;

    /** Result cap for a search whose criteria set none. */
    private static final int DEFAULT_MAX_RESULTS = 1_000;

    private static final Pattern BINARY_NOISE_PATTERN = Pattern.compile("[A-Za-z0-9+/=_-]{32,}");

    /**
     * PFS-5652: fields that get the infix wildcard ("*token*"). Restricted to the name/path and editor
     * fields where mid-token matching actually helps (e.g. finding "Müller" inside an editor display name
     * or username). Building a WildcardQuery compiles an automaton per field (CompiledAutomaton, not
     * reusable via the public API), so every extra wildcard field adds real query-build cost; the
     * remaining fields (device, extension) rely on exact + prefix, which is plenty for them.
     */
    private static final Set<String> INFIX_WILDCARD_FIELDS = new HashSet<>(
            Arrays.asList("fileName", "relativeName", "modifiedByDisplayName", "modifiedByUsername"));

    /** Pattern matching file extensions eligible for OCR fallback. */
    private static final Pattern OCR_ELIGIBLE_PATTERN =
            Pattern.compile(".*\\.(png|jpg|jpeg|tif|tiff|bmp|pdf)$", Pattern.CASE_INSENSITIVE);

    /**
     * Pattern matching plain-text file extensions. When Tika cannot detect the
     * character encoding of such a file, we fall back to decoding it as UTF-8
     * rather than discarding it (PFS: "with TXT files just assume UTF-8").
     */
    private static final Pattern PLAIN_TEXT_PATTERN = Pattern.compile(
            ".*\\.(txt|log|csv|tsv|md|json|xml|html|htm|ini|cfg|conf|properties|yml|yaml|eml)$",
            Pattern.CASE_INSENSITIVE);

    /**
     * Matches RTF files. Tika occasionally misroutes RTF to the plain-text
     * parser and then fails with "Failed to detect the character encoding";
     * these files fall back to the JDK {@link RTFEditorKit} reader. PF-1930.
     */
    private static final Pattern RTF_PATTERN =
            Pattern.compile(".*\\.rtf$", Pattern.CASE_INSENSITIVE);

    /**
     * Detects UTF-8 mojibake: multi-byte UTF-8 sequences that were decoded
     * as Latin-1/Windows-1252, producing telltale two-char sequences.
     * E.g. ä (UTF-8: C3 A4) becomes "Ã¤",
     *      ö becomes "Ã¶", ü becomes "Ã¼".
     * Covers Latin-1 Supplement (U+0080-U+00FF) and Latin Extended-A/B.
     */
    private static final Pattern MOJIBAKE_PATTERN = Pattern.compile(
            "[Â-Å][-¿]");

    private static final char REPLACEMENT_CHAR = '�';

    /**
     * Files smaller than this are content-extracted inline in phase 1 (Tika only, no OCR).
     * Default: 32 KB — covers ~65% of files in typical enterprise environments (log-normal
     * distribution, median ~4 KB). Keeps phase 1 fast (~5-15 ms/file via Tika) so metadata search
     * is available quickly.
     * <p>
     * Source: Douceur &amp; Bolosky, "A Large-Scale Study of File-System Contents",
     * Microsoft Research 1999, 140M files.
     */
    private static final long INLINE_EXTRACT_MAX_SIZE =
            Long.getLong("powerfolder.index.inlineExtractMaxSize", 32L * 1024);

    /**
     * Files larger than this are skipped for content extraction entirely. Default: 512 MB.
     * Avoids feeding huge files into Tika where extraction time and memory usage are excessive.
     * PFS-5487.
     */
    private static final long CONTENT_EXTRACT_MAX_SIZE =
            Long.getLong("powerfolder.index.contentExtractMaxSize", 512L * 1024 * 1024);

    /**
     * Files indexed before an automatic commit+refresh.
     * Override with {@code powerfolder.index.commitInterval}.
     */
    private static final int COMMIT_INTERVAL =
            Integer.getInteger("powerfolder.index.commitInterval", 50);

    // Shared Tika parser — expensive to construct, safe to reuse. AutoDetectParser and the
    // underlying CompositeParser are thread-safe (Tika creates per-call SAX handler state,
    // not per-parser state).
    private static volatile AutoDetectParser SHARED_PARSER;
    private static final Object PARSER_LOCK = new Object();

    private static final long STARTUP_DELAY_MS = Long.getLong("powerfolder.index.startupDelayMs", 60_000L);
    private static final long MIN_COMMIT_INTERVAL_MS = Long.getLong("powerfolder.index.minCommitIntervalMs", 1000L);

    /**
     * How long shutdown() waits for the background worker to finish its current file. The worker
     * only checks {@code closed} between files — giving an in-flight Tika/OCR extraction a moment
     * to complete avoids closing the IndexWriter under it and avoids callers (folder remove)
     * deleting files it is still reading ("InputStream must have > 0 bytes"). Kept short so
     * shutdown never blocks noticeably; a still-running extraction after this just logs its
     * failure and is discarded.
     */
    private static final long SHUTDOWN_WORKER_WAIT_MS = 1000L;

    // -----------------------------------------------------------------------
    // Instance fields
    // -----------------------------------------------------------------------

    /**
     * PFC-3636: The manager that has the index of a directory open, by that directory. Two managers on
     * one index is a bug in whoever mounted the folder twice, but Lucene answers it with a lock it
     * cannot grant and a stack trace that names neither folder - this names the other one.
     */
    private static final ConcurrentMap<Path, LuceneIndexManager> OPEN_INDEXES = new ConcurrentHashMap<>();

    private final Folder folder;
    private final Path indexPath;
    private final StandardAnalyzer analyzer;
    /**
     * PFS-5778: opened on first use - by the worker before it indexes, by a search before it reads - not
     * in the constructor. Opening an IndexWriter reads the segment files and maps them, which took a
     * good part of the 40 ms every subfolder cost on the request thread when a tree mounted; an index
     * nobody asks for is never opened at all. {@code null} until {@link #ensureOpen()} succeeded.
     */
    private volatile IndexWriter writer;
    private volatile SearcherManager searcherManager;
    private final Object openLock = new Object();

    private final LinkedBlockingQueue<FileInfo> indexQueue = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<FileInfo> contentQueue = new LinkedBlockingQueue<>();
    private final AtomicInteger uncommittedCount = new AtomicInteger(0);
    /** The stop signal for the worker. Also set by requestStop(), before any shutdown. */
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Guards the shutdown body so it runs exactly once, independently of the stop signal. */
    private final AtomicBoolean shutdownStarted = new AtomicBoolean(false);
    private volatile long lastCommitTime;

    /** True while the worker is running on the IO thread pool. */
    private final AtomicBoolean workerRunning = new AtomicBoolean(false);

    /** True while a full rebuild is in progress. */
    private final AtomicBoolean rebuilding = new AtomicBoolean(false);

    // ------------------------------------------------------------------------
    // Construction
    // ------------------------------------------------------------------------

    public LuceneIndexManager(Controller controller, Folder folder)
            throws IOException {
        super(controller);
        Reject.ifNull(folder, "Folder");
        this.folder = folder;
        this.indexPath = folder.getSystemSubDir().resolve("index");
        Files.createDirectories(indexPath);

        this.analyzer = new StandardAnalyzer();

        /* PFC-3626: the OCR engine is built by the first file that is actually to be read by it, not
         * here. Built here it was built on every server: the first folder to get an index unpacked the
         * training data and the native libraries and started its pooled instances, and the switch that
         * says whether OCR happens at all was never asked. */

        if (isFine()) {
            logFine(folder + ": Lucene index registered at " + indexPath.toAbsolutePath());
        }
    }

    /**
     * Opens the index if it is not open yet. Corrupt or incompatible index files (another Lucene
     * version, for example) are wiped so the index starts fresh and {@link #rebuildIndexIfRequired()}
     * finds no meta file at the next start.
     *
     * @return {@code false} if the index is shut down or could not be opened - the caller does without
     *         it, the way it does without an index that was never enabled
     */
    private boolean ensureOpen() {
        if (writer != null) {
            return true;
        }
        if (closed.get()) {
            return false;
        }
        synchronized (openLock) {
            if (writer != null) {
                return true;
            }
            if (closed.get()) {
                return false;
            }
            IndexWriter w = null;
            try {
                try {
                    w = new IndexWriter(openDirectory(indexPath), new IndexWriterConfig(analyzer));
                } catch (LockObtainFailedException e) {
                    /* Someone else has the directory open. This is NOT a corrupt index: falling
                     * through to the rebuild below would delete the index files of whoever is working
                     * with them, which is the one thing that must not happen here. Without an index
                     * this folder searches its database.
                     *
                     * OPEN_INDEXES only knows the managers of THIS process, so it answers this in one
                     * of two ways, and Lucene's own message tells them apart: NativeFSLockFactory says
                     * "held by this virtual machine" for a writer of ours that was never closed, and
                     * "held by another program" for a cluster node that still has the folder mounted on
                     * the shared storage. Dropping that message left both looking like a local folder. */
                    LuceneIndexManager holder = OPEN_INDEXES.get(indexPath);
                    logWarning(folder + ": The search index at " + indexPath + " is "
                        + (holder != null
                            ? "already open for " + holder.folder
                            : "locked elsewhere (" + e.getMessage() + ")")
                        + " - searching without it");
                    return false;
                } catch (Exception e) {
                    logWarning(folder + ": Incompatible or corrupt index, rebuilding: " + e.getMessage());
                    if (w != null) {
                        try { w.close(); } catch (Exception ignored) {}
                    }
                    deleteIndexFiles();
                    w = new IndexWriter(openDirectory(indexPath), new IndexWriterConfig(analyzer));
                }
                SearcherManager sm = new SearcherManager(w, true, true, null);
                // The searcher first: a reader of the writer sees both or neither.
                searcherManager = sm;
                writer = w;
                OPEN_INDEXES.put(indexPath, this);
                if (isFine()) {
                    logFine(folder + ": Lucene index opened at " + indexPath.toAbsolutePath());
                }
                return true;
            } catch (Exception e) {
                logWarning(folder + ": Unable to open the Lucene index: " + e, e);
                if (w != null) {
                    try { w.close(); } catch (Exception ignored) {}
                }
                return false;
            }
        }
    }

    /**
     * PFS-6082: the vault of an encrypted folder cannot map files, which the MMapDirectory of
     * {@link FSDirectory#open} needs. Off the default file system the index uses plain channels and skips the directory
     * fsync (see {@link VaultIndexDirectory}); index files are still fsynced.
     */
    private static Directory openDirectory(Path path) throws IOException {
        boolean vault = path.getFileSystem() != FileSystems.getDefault();
        return vault ? new VaultIndexDirectory(path) : FSDirectory.open(path);
    }

    /**
     * Index inside the vault of an encrypted folder: cryptofs opens no channel on a directory, so the directory fsync
     * of {@link FSDirectory#syncMetaData()} fails off Windows. Skips it, as Lucene does on Windows.
     */
    private static final class VaultIndexDirectory extends NIOFSDirectory {
        VaultIndexDirectory(Path path) throws IOException {
            super(path);
        }

        @Override
        public void syncMetaData() throws IOException {
            ensureOpen();
            deletePendingFiles();
        }
    }

    /**
     * @return whether the index is open, or can be opened, for searching. A folder whose index cannot
     *         be opened is searched through its database instead.
     */
    public boolean isSearchable() {
        return ensureOpen();
    }

    /**
     * PFS-5778: Opens the index in the background, on the bounded indexing pool (PFS-5311), so that the
     * first search after a mount finds it open. Measured on the test system: without this the first search into a
     * workspace of 130 subfolders paid 0.5 s, into one of 200 already mounted subfolders 1.8 s, the
     * second one 0.1 s. The mount itself does not wait - that was the point of opening late. During the
     * first minute after start nothing is warmed up: thousands of folders mount then, and the indexing
     * pool is meant to stay quiet in that phase; a search opens what it needs.
     */
    public void warmUp() {
        if (writer != null || closed.get()) {
            return;
        }
        long uptime = getController().getUptime();
        if (uptime >= 0 && uptime < STARTUP_DELAY_MS) {
            return;
        }
        getController().getIOProvider().startIndexing(this::ensureOpen);
    }

    /**
     * Deletes all files in the index directory. Used when the existing
     * index is incompatible (e.g. created by a different Lucene major
     * version) or corrupt. Also removes the meta file so
     * {@link #rebuildIndexIfRequired()} detects the need for a full
     * rebuild on next call.
     */
    private void deleteIndexFiles() {
        try {
            if (Files.exists(indexPath)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(indexPath)) {
                    for (Path file : stream) {
                        Files.deleteIfExists(file);
                    }
                }
            }
            if (isFine()) {
                logFine(folder + ": Index files deleted");
            }
        } catch (IOException e) {
            logWarning(folder + ": Failed to delete index files: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------------
    // Configuration (live from ConfigurationEntry)
    // ------------------------------------------------------------------------

    private boolean isExtractContentEnabled() {
        return ConfigurationEntry.SEARCH_INDEX_CONTENT_EXTRACTION_ENABLED.getValueBoolean(getController());
    }

    private boolean isOcrEnabled() {
        return ConfigurationEntry.SEARCH_INDEX_OCR_ENABLED.getValueBoolean(getController());
    }

    /**
     * PFC-3626: the OCR engine, built the first time a file is to be read by it. Unpacking the training
     * data and the native libraries and holding an instance per indexing thread is what OCR costs before
     * it has read a single page, and a server with {@code search.index.ocr.enabled=false} paid it at
     * startup - the switch was read where OCR runs, never where it was built.
     *
     * @return the engine, or {@code null} if it cannot be built here
     */
    /**
     * PFC-3626: the configured OCR languages as the engine resolves them - read from the configuration, because the
     * engine is only built when the first file asks for it.
     */
    private String ocrLanguages() {
        return TesseractOCR.resolveLanguageConfig(
            ConfigurationEntry.SEARCH_INDEX_OCR_LANGUAGES.getValue(getController()));
    }

    private TesseractOCR ocrEngine() {
        TesseractOCR engine = TesseractOCR.getInstance();
        if (engine != null) {
            return engine;
        }
        Controller controller = getController();
        String languages = ConfigurationEntry.SEARCH_INDEX_OCR_LANGUAGES.getValue(controller);
        /* 1:1 with the indexing threads - they are the only callers of performOCR, so an instance is
         * always available and the pool cannot run dry. */
        int poolSize = Math.max(1, ConfigurationEntry.SEARCH_INDEX_MAX_THREADS.getValueInt(controller));
        int maxFileSizeMB = ConfigurationEntry.SEARCH_INDEX_OCR_MAX_FILE_SIZE_MB.getValueInt(controller);
        TesseractOCR.initInstance(languages, poolSize, maxFileSizeMB);
        return TesseractOCR.getInstance();
    }

    private static AutoDetectParser getSharedParser() {
        if (SHARED_PARSER == null) {
            synchronized (PARSER_LOCK) {
                if (SHARED_PARSER == null) {
                    SHARED_PARSER = new AutoDetectParser();
                }
            }
        }
        return SHARED_PARSER;
    }

    // ------------------------------------------------------------------------
    // Smart rebuild check
    // ------------------------------------------------------------------------

    /**
     * Determines whether the index needs a full rebuild. Checks:
     * <ol>
     *   <li>Index format version (detects Lucene/Tika/OCR library upgrades)</li>
     *   <li>File-count plausibility (stored count vs. actual file count)</li>
     *   <li>Index corruption (cannot open a reader)</li>
     *   <li>Content extraction or OCR newly enabled — PFS-5311</li>
     *   <li>Admin triggered "rebuild all indexes" — PFS-5311</li>
     * </ol>
     *
     * @param currentFileCount the number of files currently known to the folder
     * @return true if a rebuild is required
     */
    public boolean isRebuildRequired(int currentFileCount) {
        Path metaFile = indexPath.resolve(META_FILE_NAME);

        // 1) No meta file → first run or wiped index
        if (!Files.exists(metaFile)) {
            if (isFine()) {
                logFine(folder + ": No index meta file found — rebuild required");
            }
            return true;
        }

        // 2) Parse meta
        Properties meta;
        try {
            meta = new Properties();
            try (InputStream in = Files.newInputStream(metaFile)) {
                meta.load(in);
            }

            int storedVersion = Integer.parseInt(meta.getProperty("formatVersion", "0"));
            int storedFileCount = Integer.parseInt(meta.getProperty("fileCount", "-1"));

            // Version mismatch → library upgrade
            if (storedVersion != INDEX_FORMAT_VERSION) {
                if (isFine()) {
                    logFine(folder + ": Index format version mismatch (stored=" + storedVersion
                            + ", current=" + INDEX_FORMAT_VERSION + ") — rebuild required");
                }
                return true;
            }

            // Gross file-count mismatch (>20% drift or negative stored)
            if (storedFileCount < 0
                    || Math.abs(storedFileCount - currentFileCount) > Math.max(currentFileCount * 0.20, 50)) {
                if (isFine()) {
                    logFine(folder + ": File count drift (stored=" + storedFileCount
                            + ", actual=" + currentFileCount + ") — rebuild required");
                }
                return true;
            }
        } catch (Exception e) {
            logWarning(folder + ": Failed to read index meta: " + e.getMessage() + " — rebuild required");
            return true;
        }

        // 3) Verify index is readable - if it is open. An index not opened yet is verified by ensureOpen
        //    when its turn comes: a corrupt one is wiped there, and the missing meta file orders the rebuild.
        SearcherManager sm = searcherManager;
        if (sm != null) {
            try {
                IndexSearcher s = sm.acquire();
                try { s.getIndexReader().numDocs(); }
                finally { sm.release(s); }
            } catch (Exception e) {
                logWarning(folder + ": Index corrupt — rebuild required");
                return true;
            }
        }

        // 4) PFS-5311: content extraction was off and is now on
        boolean prevContentExtraction =
                Boolean.parseBoolean(meta.getProperty("contentExtraction.enabled", "false"));
        if (isExtractContentEnabled() && !prevContentExtraction) {
            logInfo(folder + ": Reindex required — content extraction enabled");
            return true;
        }

        // 5) PFS-5311: OCR was off and is now on
        boolean prevOcr = Boolean.parseBoolean(meta.getProperty("ocr.enabled", "false"));
        if (isOcrEnabled() && !prevOcr) {
            logInfo(folder + ": Reindex required — OCR enabled");
            return true;
        }

        // 6) OCR languages expanded — new languages added require re-OCR
        String prevOcrLangs = meta.getProperty("ocr.languages", "");
        String currentOcrLangs = ocrLanguages();
        if (isOcrEnabled() && !currentOcrLangs.isEmpty() && !prevOcrLangs.isEmpty()) {
            Set<String> prevSet = new HashSet<>(Arrays.asList(prevOcrLangs.split("\\+")));
            Set<String> currentSet = new HashSet<>(Arrays.asList(currentOcrLangs.split("\\+")));
            if (!prevSet.containsAll(currentSet)) {
                logInfo(folder + ": Reindex required — OCR languages expanded (was: "
                        + prevOcrLangs + ", now: " + currentOcrLangs + ")");
                return true;
            }
        }

        // 7) PFS-5311: admin triggered "rebuild all indexes"
        long lastRebuilt = Long.parseLong(meta.getProperty("lastRebuilt", "0"));
        String rebuildBeforeStr = ConfigurationEntry.SEARCH_INDEX_REBUILD_BEFORE.getValue(getController());
        long rebuildBefore = Long.parseLong(rebuildBeforeStr != null ? rebuildBeforeStr : "0");
        if (rebuildBefore > 0 && lastRebuilt < rebuildBefore) {
            logInfo(folder + ": Reindex required — admin triggered rebuild (lastRebuilt="
                    + new Date(lastRebuilt) + ", rebuildBefore=" + new Date(rebuildBefore) + ")");
            return true;
        }

        if (isFine()) {
            logFine(folder + ": Index is up-to-date");
        }
        return false;
    }

    /**
     * Persists index metadata and capabilities after a successful rebuild or significant update.
     */
    private void writeIndexMeta(int fileCount) {
        Path metaFile = indexPath.resolve(META_FILE_NAME);
        Properties props = new Properties();
        props.setProperty("formatVersion", String.valueOf(INDEX_FORMAT_VERSION));
        props.setProperty("fileCount", String.valueOf(fileCount));
        props.setProperty("lastRebuilt", String.valueOf(System.currentTimeMillis()));
        props.setProperty("contentExtraction.enabled", String.valueOf(isExtractContentEnabled()));
        props.setProperty("ocr.enabled", String.valueOf(isOcrEnabled()));
        if (isOcrEnabled()) {
            props.setProperty("ocr.languages", ocrLanguages());
        }

        try (OutputStream out = Files.newOutputStream(metaFile)) {
            props.store(out, "PowerFolder Lucene index metadata — do not edit");
        } catch (IOException e) {
            logWarning(folder + ": Failed to write index meta: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------------
    // Public API — non-blocking, queue-based
    // ------------------------------------------------------------------------

    /**
     * Queues files for background indexing. Returns immediately. Nothing is accepted once
     * {@link #shutdown()} has begun - see {@link #closed}.
     */
    public void indexFiles(Collection<FileInfo> files) {
        if (closed.get() || files == null || files.isEmpty()) return;
        indexQueue.addAll(files);
        ensureWorkerRunning();
        if (isFine()) {
            logFine(folder + ": Queued " + files.size() + " files");
        }
    }

    /**
     * Queues deleted files for re-indexing with deleted flag.
     * Returns immediately. The worker reads {@code isDeleted()} and
     * sets the flag accordingly.
     */
    public void markDeleted(Collection<FileInfo> files) {
        if (closed.get() || files == null || files.isEmpty()) return;
        indexQueue.addAll(files);
        ensureWorkerRunning();
    }

    /**
     * Permanently removes files from the index. Synchronous — purge
     * must be immediate so recycle bin views don't show stale entries.
     */
    public void purgeFiles(Collection<FileInfo> files) {
        if (closed.get() || files == null || files.isEmpty()) return;
        if (!ensureOpen() || !writer.isOpen()) return;
        try {
            for (FileInfo fileInfo : files) {
                writer.deleteDocuments(
                        new Term("docId", buildDocId(fileInfo)));
            }
            commitAndRefresh();
            if (isFine()) {
                logFine(folder + ": Purged " + files.size() + " files from index");
            }
        } catch (Exception e) {
            logWarning(folder + ": Purge failed: " + e.getMessage());
        }
    }

    /**
     * Wipes the index synchronously and queues all files for
     * re-indexing in the background.
     */
    /**
     * Wipes the index synchronously and queues all known files/directories for re-indexing
     * in the background.
     */
    public void rebuildIndex() {
        indexQueue.clear();
        rebuilding.set(true);

        Collection<FileInfo> files = folder.getKnownFiles();
        Collection<? extends FileInfo> dirs = folder.getKnownDirectories();
        indexQueue.addAll(files);
        indexQueue.addAll(dirs);

        ensureWorkerRunning();
        int queued = files.size() + dirs.size();
        /* PFS-5865: a workspace rebuilding its index is worth a line; its subfolders are not. A
         * workspace of hundreds of them writes hundreds of lines for one rebuild, and the few files of a
         * single subfolder say nothing about it. */
        if (queued > 0 && !folder.isSubFolder()) {
            logInfo(folder + ": Rebuild queued — " + queued + " files");
        } else if (isFine()) {
            logFine(folder + ": Rebuild queued — " + queued + " files");
        }
    }

    public boolean rebuildIndexIfRequired() {
        int currentFileCount = folder.getKnownFiles().size() + folder.getKnownDirectories().size();
        if (isRebuildRequired(currentFileCount)) {
            rebuildIndex();
            return true;
        }
        return false;
    }

    public void updateIndex(ScanResult scanResult) {
        Reject.ifNull(scanResult, "ScanResult");
        if (closed.get() || !scanResult.isChangeDetected()) return;

        int count = 0;
        for (FileInfo f : safe(scanResult.getNewFiles())) {
            indexQueue.add(f); count++;
        }
        for (FileInfo f : safe(scanResult.getChangedFiles())) {
            indexQueue.add(f); count++;
        }
        for (FileInfo f : safe(scanResult.getRestoredFiles())) {
            indexQueue.add(f); count++;
        }
        for (FileInfo f : safe(scanResult.getDeletedFiles())) {
            indexQueue.add(f); count++;
        }

        ensureWorkerRunning();
        if (isFine()) {
            logFine(folder + ": Queued " + count + " index updates");
        }
    }

    // ------------------------------------------------------------------------
    // Worker management
    // ------------------------------------------------------------------------

    /**
     * Ensures exactly one worker is running on the dedicated indexing thread pool. If the worker
     * has already finished (queue was empty) and new work arrives, it is restarted.
     * <p>
     * PFS-5311: Uses {@code IOProvider.startIndexing()} which is bounded, preventing hundreds of
     * concurrent workers across folders. Also respects the startup delay gate so indexing doesn't
     * saturate the node during boot.
     */
    private void ensureWorkerRunning() {
        if (closed.get()) return;
        if (workerRunning.compareAndSet(false, true)) {
            Future<?> future = getController().getIOProvider().startIndexing(this::workerLoop);
            if (future == null) {
                workerRunning.set(false);
                if (isFine()) {
                    logFine(folder + ": Indexing worker rejected — pool full, will retry on next change");
                }
            }
        }
    }

    /**
     * PFS-5311: Waits until the server has been up for at least 60s so indexing doesn't saturate
     * the node during startup.
     *
     * @return true if the wait completed, false if interrupted
     */
    private boolean waitForStartup() {
        long uptime = getController().getUptime();
        if (uptime >= 0 && uptime < STARTUP_DELAY_MS) {
            long waitMs = STARTUP_DELAY_MS - uptime;
            if (isFine()) {
                logFine(folder + ": Indexing delayed " + (waitMs / 1000) + "s (server uptime "
                        + (uptime / 1000) + "s)");
            }
            // Wait in slices and re-check closed, so a shutdown during the
            // startup delay doesn't have to wait for the full delay to elapse.
            Waiter waiter = new Waiter(waitMs);
            try {
                while (!closed.get() && !waiter.isTimeout()) {
                    waiter.waitABit();
                }
            } catch (Waiter.WaiterInterruptedException e) {
                workerRunning.set(false);
                return false;
            }
            if (closed.get()) {
                workerRunning.set(false);
                return false;
            }
        }
        return true;
    }

    /**
     * Single worker loop: polls FileInfo objects from the queue and indexes them. Commits
     * periodically. Exits when the queue is empty — will be restarted by
     * {@link #ensureWorkerRunning()} when new work arrives.
     */
    private void workerLoop() {
        if (!waitForStartup()) {
            return;
        }

        if (isFine()) {
            logFine(folder + ": Index worker started");
        }
        if (!ensureOpen()) {
            // Nothing to write into - the queue is dropped, the meta file (if any) still describes
            // whatever is on disk, and the next start decides again.
            indexQueue.clear();
            contentQueue.clear();
            rebuilding.set(false);
            workerRunning.set(false);
            return;
        }

        try {
            if (rebuilding.get()) {
                if (writer.isOpen()) {
                    try {
                        writer.deleteAll();
                        commitAndRefresh();
                        if (isFine()) {
                            logFine(folder + ": Index wiped for rebuild");
                        }
                    } catch (Exception e) {
                        logWarning(folder + ": Failed to wipe index: " + e.getMessage());
                        rebuilding.set(false);
                        return;
                    }
                }
            }

            // Phase 1: index metadata (fast)
            while (!closed.get()) {
                FileInfo fileInfo = indexQueue.poll(100, TimeUnit.MILLISECONDS);
                if (fileInfo == null) {
                    if (uncommittedCount.get() > 0) {
                        commitAndRefresh();
                    }
                    break;
                }
                try {
                    doIndexFile(fileInfo);
                } catch (OutOfMemoryError oom) {
                    logSevere(folder + ": OOM while indexing " + fileInfo.toDetailString()
                            + ": " + oom.getMessage());
                    throw oom;
                } catch (Exception e) {
                    // Quiet once closed: the folder is going away, so a file it cannot read any
                    // more is expected, not a defect.
                    if (closed.get()) {
                        logFine(folder + ": Index skipped for " + fileInfo + ": " + e.getMessage());
                    } else {
                        logWarning(folder + ": Failed to index " + fileInfo + ": " + e.getMessage());
                    }
                }
            }

            rebuilding.set(false);

            // Phase 2: extract and index content (slow, Tika/OCR)
            while (!closed.get()) {
                FileInfo fileInfo = contentQueue.poll(100, TimeUnit.MILLISECONDS);
                if (fileInfo == null) {
                    if (uncommittedCount.get() > 0) {
                        commitAndRefresh();
                    }
                    // Both phases done — persist meta so rebuild isn't
                    // re-triggered on next startup. Never during shutdown:
                    // shutdown() empties the queues and deletes the meta file
                    // to force a rebuild — writing it here would cancel that.
                    if (!closed.get()) {
                        writeIndexMeta(getIndexEntryCount());
                    }
                    break;
                }
                // New metadata items take priority
                if (!indexQueue.isEmpty()) {
                    contentQueue.add(fileInfo);
                    break;
                }
                try {
                    doIndexContent(fileInfo);
                } catch (OutOfMemoryError oom) {
                    logSevere(folder + ": OOM during content extraction of " + fileInfo.toDetailString()
                            + ": " + oom.getMessage());
                    throw oom;
                } catch (Exception e) {
                    if (closed.get()) {
                        logFine(folder + ": Extraction skipped for " + fileInfo + ": " + e.getMessage());
                    } else {
                        logWarning(folder + ": Content extraction failed for " + fileInfo + ": "
                                + e.getMessage());
                    }
                }
                throttleExtraction();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            // On shutdown the writer may already be closed — shutdown()
            // commits itself, so skip the final commit here.
            if (!closed.get() && uncommittedCount.get() > 0) {
                commitAndRefresh();
            }
            workerRunning.set(false);

            if (!indexQueue.isEmpty() || !contentQueue.isEmpty()) {
                if (!closed.get()) {
                    ensureWorkerRunning();
                }
            }

            if (isFine()) {
                logFine(folder + ": Index worker stopped (metadata pending: " + indexQueue.size()
                        + ", content pending: " + contentQueue.size() + ")");
            }
        }
    }

    // ------------------------------------------------------------------------
    // Core indexing (called by worker)
    // ------------------------------------------------------------------------

    // -----------------------------------------------------------------------
    // Index versioning — bump when Lucene/Tika/OCR libs change in a way
    // that makes existing index data incompatible or stale.
    // -----------------------------------------------------------------------
    private static final int INDEX_FORMAT_VERSION = 19;

    private Document buildDocument(FileInfo fileInfo) {
        String docId = buildDocId(fileInfo);
        Document doc = new Document();

        String fileName = fileInfo != null
                ? fileInfo.getFilenameOnly() : "";
        String extension = fileInfo.getExtension() != null
                ? fileInfo.getExtension() : "";
        String relativeName = fileInfo.getRelativeName() != null
                ? fileInfo.getRelativeName() : "";

        doc.add(new StringField("docId", docId, Field.Store.YES));
        doc.add(new StringField("folderId", folder.getId(), Field.Store.YES));
        doc.add(new StoredField("folderName", folder.getName()));
        doc.add(new TextField("fileName", text(fileName), Field.Store.YES));
        doc.add(new StoredField("extension", extension));
        doc.add(new StringField("extensionExact", term(extension.toLowerCase(Locale.ROOT)), Field.Store.NO));
        doc.add(new TextField("relativeName", text(relativeName), Field.Store.YES));
        doc.add(new StringField("relativeNameExact", term(relativeName.toLowerCase(Locale.ROOT)),
                Field.Store.NO));
        long modifiedDate = fileInfo.getModifiedDate() != null ? fileInfo.getModifiedDate().getTime() : 0;
        doc.add(new LongPoint("modifiedDate", modifiedDate));
        doc.add(new StoredField("modifiedDate", modifiedDate));
        doc.add(new NumericDocValuesField("modifiedDate", modifiedDate));
        doc.add(new LongPoint("size", fileInfo.getSize()));
        doc.add(new StoredField("size", fileInfo.getSize()));
        doc.add(new NumericDocValuesField("size", fileInfo.getSize()));
        doc.add(new SortedDocValuesField("nameSort",
                new BytesRef(fileName.toLowerCase(Locale.ROOT))));
        doc.add(new StoredField("version", fileInfo.getVersion()));
        if (StringUtils.isNotBlank(fileInfo.getOID())) {
            doc.add(new StoredField("oid", fileInfo.getOID()));
        }
        if (StringUtils.isNotBlank(fileInfo.getHashes())) {
            doc.add(new StoredField("hashes", fileInfo.getHashes()));
        }
        if (StringUtils.isNotBlank(fileInfo.getTags())) {
            doc.add(new StoredField("tags", fileInfo.getTags()));
            List<String> tagList = fileInfo.getTagsList();
            if (!tagList.isEmpty()) {
                doc.add(new TextField("tags", text(String.join(" ", tagList)), Field.Store.NO));
                for (String tag : tagList) {
                    /* Tags are always matched case-insensitively: the term is normalized the same way here
                     * and in the tagsExact query below - lowercased and trimmed. */
                    doc.add(new StringField("tagsExact", term(tag.toLowerCase(Locale.ROOT).trim()),
                        Field.Store.NO));
                }
            }
        }

        AccountInfo modAccount = fileInfo.getModifiedByAccount();
        if (modAccount != null) {
            if (StringUtils.isNotBlank(modAccount.getOID())) {
                doc.add(new StringField("modifiedByAccountId", modAccount.getOID(), Field.Store.YES));
            }
            if (StringUtils.isNotBlank(modAccount.getDisplayName())) {
                doc.add(new TextField("modifiedByDisplayName", text(modAccount.getDisplayName()),
                    Field.Store.YES));
                addSuggestField(doc, "modifiedByDisplayNameExact", modAccount.getDisplayName());
            }
            if (StringUtils.isNotBlank(modAccount.getUsername())) {
                doc.add(new TextField("modifiedByUsername", text(modAccount.getUsername()), Field.Store.YES));
            }
        }
        MemberInfo modDevice = fileInfo.getModifiedBy();
        if (modDevice != null) {
            if (StringUtils.isNotBlank(modDevice.id)) {
                doc.add(new StringField("modifiedByDeviceId", modDevice.id, Field.Store.YES));
            }
            if (StringUtils.isNotBlank(modDevice.nick)) {
                doc.add(new TextField("modifiedByDeviceName", text(modDevice.nick), Field.Store.YES));
                addSuggestField(doc, "modifiedByDeviceNameExact", modDevice.nick);
            }
        }

        doc.add(new StringField("deleted",
                fileInfo.isDeleted() ? "true" : "false", Field.Store.YES));

        doc.add(new StringField("isDir",
                fileInfo.isDiretory() ? "true" : "false", Field.Store.YES));

        String category = fileInfo.isDiretory()
                ? DocumentType.FOLDER : DocumentType.categoryOf(extension);
        doc.add(new StringField("category", category, Field.Store.YES));

        return doc;
    }

    /**
     * Phase 1: indexes metadata. Small files get content extracted
     * inline (Tika only, no OCR) for immediate searchability.
     * Larger files are queued for phase 2 (full extraction with OCR).
     */
    private void doIndexFile(FileInfo fileInfo) {
        if (fileInfo.isLookupInstance()) return;
        if (!writer.isOpen()) return;
        try {
            Document doc = buildDocument(fileInfo);

            if (!fileInfo.isDeleted() && !fileInfo.isDiretory() && isExtractContentEnabled() && isContentExtractable(fileInfo)) {
                if (fileInfo.getSize() <= INLINE_EXTRACT_MAX_SIZE) {
                    Metadata metadata = new Metadata();
                    String content = extractContentTikaOnly(fileInfo, metadata);
                    throttleExtraction();
                    if (content != null && !content.isBlank()) {
                        doc.add(new TextField("content", text(stripBinaryNoise(content)), Field.Store.NO));
                        addMetadataFields(doc, metadata);
                    } else {
                        contentQueue.add(fileInfo);
                    }
                } else {
                    contentQueue.add(fileInfo);
                }
            }

            writer.updateDocument(new Term("docId", buildDocId(fileInfo)), doc);

            if (uncommittedCount.incrementAndGet() >= COMMIT_INTERVAL && isCommitIntervalReached()) {
                commitAndRefresh();
            }
        } catch (AlreadyClosedException e) {
            if (isFine()) {
                logFine(folder + ": Index closed while indexing " + fileInfo);
            }
        } catch (Exception e) {
            logWarning(folder + ": Index error for " + fileInfo + ": " + e.getMessage());
        }
    }

    /**
     * Phase 2: re-indexes with extracted content (Tika/OCR, slow).
     */
    private void doIndexContent(FileInfo fileInfo) {
        if (fileInfo.isDiretory()) return;
        if (!isContentExtractable(fileInfo)) return;
        try {
            Metadata metadata = new Metadata();
            String content = extractContent(fileInfo, metadata);
            if (content == null || content.isBlank()) {
                if (isFine()) {
                    logFine(folder + ": No content extracted for " + fileInfo);
                }
                return;
            }

            if (!writer.isOpen()) {
                if (isFine()) {
                    logFine(folder + ": IndexWriter closed, skipping " + fileInfo);
                }
                return;
            }
            Document doc = buildDocument(fileInfo);
            doc.add(new TextField("content", text(stripBinaryNoise(content)), Field.Store.NO));
            addMetadataFields(doc, metadata);
            writer.updateDocument(
                    new Term("docId", buildDocId(fileInfo)), doc);
            if (isFine()) {
                logFine(folder + ": Indexed content (" + content.length() + " chars) for " + fileInfo);
            }

            if (uncommittedCount.incrementAndGet() >= COMMIT_INTERVAL && isCommitIntervalReached()) {
                commitAndRefresh();
            }
        } catch (AlreadyClosedException e) {
            /* PFS-5865: the folder was unmounted while its queue was still draining - the check above
             * and the write cannot be one step. Nothing to act on, and nothing is lost: the file is
             * indexed again with the folder. */
            if (isFine()) {
                logFine(folder + ": Index closed while extracting " + fileInfo);
            }
        } catch (Exception e) {
            logWarning(folder + ": Content extraction error for " + fileInfo + ": " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------------
    // Content extraction (Tika + encoding repair + OCR)
    // ------------------------------------------------------------------------

    static String stripBinaryNoise(String content) {
        if (content == null || content.isEmpty()) {
            return content;
        }
        return BINARY_NOISE_PATTERN.matcher(content).replaceAll(" ");
    }

    private boolean isContentExtractable(FileInfo fileInfo) {
        String ext = fileInfo.getExtension();
        if (ext == null || ext.isEmpty()) {
            return false;
        }
        String configured = ConfigurationEntry.SEARCH_INDEX_CONTENT_EXTENSIONS.getValue(getController());
        return configured != null && configured.toLowerCase(Locale.ROOT).contains(ext.toLowerCase(Locale.ROOT));
    }

    /**
     * PFS-5653: adds a non-analyzed copy of a value for {@link #suggestTerms(String, String)}. The analyzed
     * fields hold one term per word, so suggesting from them offers "jane" and "doe" instead of "Jane Doe".
     * Lowercased and trimmed like the other {@code *Exact} fields, which keeps the prefix scan
     * case-insensitive - searching is case-insensitive too, so a lowercase suggestion still matches.
     */
    private static void addSuggestField(Document doc, String field, String value) {
        doc.add(new StringField(field, term(value.toLowerCase(Locale.ROOT).trim()), Field.Store.NO));
    }

    /**
     * PFS-5865: Lucene refuses a term above 32766 bytes and the refusal aborts the whole document, so a
     * single long run of characters - a draw.io diagram pasted into a file, a base64 blob - cost the file
     * its place in the index entirely: not even its name was findable. A run is broken into terms of
     * {@link #MAX_TERM_CHARS} instead, which keeps the text searchable and costs the run, not the file.
     */
    static String text(String value) {
        if (value == null || value.length() <= MAX_TERM_CHARS) {
            return value;
        }
        StringBuilder capped = new StringBuilder(value.length() + value.length() / MAX_TERM_CHARS);
        int run = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c)) {
                run = 0;
            } else if (++run > MAX_TERM_CHARS) {
                capped.append(' ');
                run = 1;
            }
            capped.append(c);
        }
        return capped.toString();
    }

    /**
     * PFS-5865: the same limit for a value that is ONE term - it is not split, it is cut. Nobody searches
     * exactly for eight thousand characters, so what is beyond them can only cost the document.
     */
    static String term(String value) {
        return value != null && value.length() > MAX_TERM_CHARS
            ? value.substring(0, MAX_TERM_CHARS) : value;
    }

    /**
     * Builds Tika {@link Metadata} carrying the file name as a resource-name
     * hint. Tika's {@code AutoDetectParser} uses the file extension to pick a
     * parser; without the hint an RTF (and other extension-typed formats) can
     * be misdetected as text/plain and then fail charset detection. PF-1930.
     */
    private static Metadata filenameHint(Metadata metadata, Path filePath) {
        Path name = filePath.getFileName();
        if (name != null) {
            metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, name.toString());
        }
        return metadata;
    }

    /**
     * PFS-5653: the title and author a document carries in its own metadata - a PDF names both. They are no
     * filters of their own: the title joins what a name search looks at, the author what a "changed by"
     * search looks at, so a document found by its title or written by someone shows up without anyone
     * having to know that PDFs carry metadata at all.
     */
    private static void addMetadataFields(Document doc, Metadata metadata) {
        if (metadata == null) {
            return;
        }
        String title = metadata.get(TikaCoreProperties.TITLE);
        if (StringUtils.isNotBlank(title)) {
            doc.add(new TextField("docTitle", text(title), Field.Store.YES));
        }
        String author = metadata.get(TikaCoreProperties.CREATOR);
        if (StringUtils.isNotBlank(author)) {
            doc.add(new TextField("docAuthor", text(author), Field.Store.YES));
        }
    }

    private String extractContentTikaOnly(FileInfo fileInfo, Metadata metadata) {
        Path filePath = fileInfo.getDiskFile(folder);
        if (filePath == null || !Files.exists(filePath)) {
            if (isFine()) {
                logFine(folder + ": File not found on disk for content extraction: " + fileInfo.getRelativeName()
                        + " (resolved path: " + filePath + ")");
            }
            return null;
        }

        try (InputStream stream = new BufferedInputStream(Files.newInputStream(filePath), 256 * 1024)) {
            BodyContentHandler handler = new BodyContentHandler(ConfigurationEntry.SEARCH_INDEX_MAX_TEXT_LENGTH.getValueInt(getController()));
            getSharedParser().parse(stream, handler, filenameHint(metadata, filePath), new ParseContext());
            String text = handler.toString();
            if (text != null && !text.isBlank()) {
                if (!hasEncodingIssues(text)) return text;
                String repaired = repairEncoding(text);
                if (repaired != null && !hasEncodingIssues(repaired)) {
                    return repaired;
                }
                return stripEncodingArtifacts(text);
            }
        } catch (IOException | SAXException | TikaException | RuntimeException e) {
            String fallback = readPlainTextFallback(filePath);
            if (fallback == null) {
                if (isFine()) {
                    logFine(folder + ": Tika extraction failed for " + fileInfo + ": " + e.getMessage());
                }
            }
            return fallback;
        }
        return null;
    }

    private String readPlainTextFallback(Path filePath) {
        String name = filePath.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".txt") && !name.endsWith(".md") && !name.endsWith(".csv") && !name.endsWith(".log")) {
            return null;
        }
        try {
            long size = Files.size(filePath);
            if (size > INLINE_EXTRACT_MAX_SIZE) return null;
            return Files.readString(filePath, StandardCharsets.UTF_8);
        } catch (IOException e) {
            try {
                return Files.readString(filePath, StandardCharsets.ISO_8859_1);
            } catch (IOException ignored) {
                return null;
            }
        }
    }

    /**
     * Fallback RTF-to-text extraction using the JDK's built-in
     * {@link RTFEditorKit}. Used when Tika cannot detect the character encoding
     * of an RTF document. Strips the RTF control words, leaving the readable
     * text so the file stays searchable. PF-1930.
     *
     * @return the extracted text, or null if the file could not be read as RTF
     */
    private String readRtf(Path filePath) {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(filePath), 64 * 1024)) {
            RTFEditorKit kit = new RTFEditorKit();
            DefaultStyledDocument doc = new DefaultStyledDocument();
            kit.read(in, doc, 0);
            String text = doc.getText(0, doc.getLength());
            return text != null && !text.isBlank() ? text : null;
        } catch (IOException | BadLocationException e) {
            if (isFine()) {
                logFine(folder + ": RTF fallback extraction failed for " + filePath + ": " + e.getMessage());
            }
            return null;
        }
    }

    private String extractContent(FileInfo fileInfo, Metadata metadata) {
        Path filePath = fileInfo.getDiskFile(folder);
        if (filePath == null || !Files.exists(filePath)) {
            if (isFine()) {
                logFine(folder + ": File not found on disk for content extraction: "
                        + fileInfo.getRelativeName() + " (resolved path: " + filePath + ")");
            }
            return null;
        }

        try {
            if (Files.size(filePath) > CONTENT_EXTRACT_MAX_SIZE) {
                if (isFine()) {
                    logFine(folder + ": Skipping content extraction for " + fileInfo + " (file too large)");
                }
                return null;
            }
        } catch (IOException ignored) {}

        String tikaText = null;

        // 1) Tika text extraction (shared parser, no per-file init cost)
        BodyContentHandler handler =
                new BodyContentHandler(ConfigurationEntry.SEARCH_INDEX_MAX_TEXT_LENGTH.getValueInt(getController()));
        try (InputStream stream = new BufferedInputStream(Files.newInputStream(filePath), 256 * 1024)) {
            getSharedParser().parse(stream, handler, filenameHint(metadata, filePath), new ParseContext());
            String text = handler.toString();
            if (text != null && !text.isBlank()) {
                tikaText = text;
            }
        } catch (IOException | SAXException | TikaException | RuntimeException e) {
            // Tika aborted mid-parse: write limit reached (SAXException when the file
            // exceeds maxTextLength), a malformed/corrupt document, or an I/O error.
            // PFS-5865: a parser that breaks on a file of its own format throws where nothing declares
            // it - the RTF parser answers a malformed file with an IndexOutOfBoundsException. Caught
            // here with the rest, the partial text is kept and the file stays searchable.
            // In every case BodyContentHandler retains the text emitted before the
            // abort — keep that partial text instead of discarding it, so the file
            // stays at least partially searchable.
            String partial = handler.toString();
            if (partial != null && !partial.isBlank()) {
                tikaText = partial;
                if (isFine()) {
                    logFine(folder + ": Using partial content (" + partial.length()
                            + " chars) after " + e.getClass().getSimpleName() + " for " + fileInfo);
                }
            } else if (RTF_PATTERN.matcher(filePath.toString()).matches()) {
                // Tika misroutes RTF to the plain-text parser when it cannot
                // detect the charset ("Failed to detect the character encoding
                // of a document"). Fall back to the JDK RTF reader, which strips
                // the control words and leaves the readable text searchable.
                String rtf = readRtf(filePath);
                if (rtf != null && !rtf.isBlank()) {
                    tikaText = rtf;
                    if (isFine()) {
                        logFine(folder + ": Decoded RTF via fallback (" + rtf.length()
                                + " chars) after " + e.getClass().getSimpleName() + " for " + fileInfo);
                    }
                } else if (isFine()) {
                    logFine(folder + ": Tika content extraction failed for " + fileInfo + ": " + e.getMessage());
                }
            } else if (PLAIN_TEXT_PATTERN.matcher(filePath.toString()).matches()) {
                // Tika gave up (typically "Failed to detect the character
                // encoding of a document") but the file is plain text — decode
                // it as UTF-8 (malformed bytes replaced) so it stays searchable.
                String plain = readAsUtf8(filePath);
                if (plain != null && !plain.isBlank()) {
                    tikaText = plain;
                    if (isFine()) {
                        logFine(folder + ": Decoded plain text as UTF-8 (" + plain.length()
                                + " chars) after " + e.getClass().getSimpleName() + " for " + fileInfo);
                    }
                } else if (isFine()) {
                    logFine(folder + ": Tika content extraction failed for " + fileInfo + ": " + e.getMessage());
                }
            } else if (isFine()) {
                logFine(folder + ": Tika content extraction failed for " + fileInfo + ": " + e.getMessage());
            }
        }

        // 2) Tika extracted usable text — use it (with encoding repair if
        //    needed). Text-bearing files (text PDFs, Office docs, …) never fall
        //    through to OCR here: OCR only runs when Tika produced nothing.
        if (tikaText != null) {
            if (!hasEncodingIssues(tikaText)) {
                return tikaText;
            }

            String repaired = repairEncoding(tikaText);
            if (repaired != null && !hasEncodingIssues(repaired)) {
                if (isFine()) {
                    logFine(folder + ": Repaired encoding for " + fileInfo);
                }
                return repaired;
            }

            // Encoding still imperfect, but Tika did extract text — keep the
            // strippable remainder searchable rather than discarding it for OCR.
            return stripEncodingArtifacts(tikaText);
        }

        // 3) Tika produced no text (scanned PDF, image, …) — OCR fallback.
        if (!isOcrEnabled()) {
            if (isFine()) {
                logFine(folder + ": OCR disabled (search.index.ocr.enabled=false) for " + fileInfo);
            }
            return null;
        }
        if (!OCR_ELIGIBLE_PATTERN.matcher(filePath.toString()).matches()) {
            if (isFine()) {
                logFine(folder + ": File type not OCR-eligible for " + fileInfo);
            }
            return null;
        }
        try {
            TesseractOCR engine = ocrEngine();
            if (engine == null) {
                logWarning(folder + ": OCR is on but the engine is not available for " + fileInfo);
                return null;
            }
            String ocrText = engine.performOCR(filePath);
            if (ocrText != null && !ocrText.isBlank()) {
                if (isFine()) {
                    logFine(folder + ": OCR extracted " + ocrText.length() + " chars from " + fileInfo);
                }
                return ocrText;
            }
        } catch (NoClassDefFoundError e) {
            logWarning(folder + ": OCR unavailable for " + fileInfo);
        }

        return null;
    }

    /**
     * Decodes a plain-text file as UTF-8, replacing malformed/unmappable bytes
     * with U+FFFD instead of failing. Used as a fallback when Tika cannot detect
     * the file's character encoding. Honours {@code SEARCH_INDEX_MAX_TEXT_LENGTH}
     * so we never pull an unbounded amount of text into memory.
     */
    private String readAsUtf8(Path filePath) {
        int maxLen = ConfigurationEntry.SEARCH_INDEX_MAX_TEXT_LENGTH.getValueInt(getController());
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        StringBuilder sb = new StringBuilder();
        try (Reader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(filePath), decoder))) {
            char[] buf = new char[8 * 1024];
            int read;
            while (sb.length() < maxLen && (read = reader.read(buf)) != -1) {
                sb.append(buf, 0, Math.min(read, maxLen - sb.length()));
            }
        } catch (IOException e) {
            logWarning(folder + ": UTF-8 fallback read failed for " + filePath + ": " + e.getMessage());
            return null;
        }
        return sb.toString();
    }

    /**
     * Detects common encoding issues in extracted text:
     * <ul>
     *   <li>U+FFFD replacement characters (source bytes were invalid
     *       in the decoder's charset, e.g. Latin-1 bytes fed to a
     *       UTF-8 decoder)</li>
     *   <li>Mojibake sequences (UTF-8 multi-byte sequences misread as
     *       Latin-1/Windows-1252, e.g. ä appearing as
     *       "Ã¤")</li>
     * </ul>
     */
    private static boolean hasEncodingIssues(String text) {
        if (text.indexOf(REPLACEMENT_CHAR) >= 0) {
            return true;
        }
        return MOJIBAKE_PATTERN.matcher(text).find();
    }

    /**
     * Attempts to repair common encoding mismatches:
     * <ol>
     *   <li><b>UTF-8 as Latin-1:</b> Text was UTF-8 but decoded as
     *       ISO-8859-1, producing mojibake like "Ã¤" for
     *       ä. Fix: re-encode as Latin-1 bytes, decode as
     *       UTF-8.</li>
     *   <li><b>UTF-8 as Windows-1252:</b> Same principle but with
     *       Windows-1252 (superset of Latin-1 in 0x80-0x9F range,
     *       covers smart quotes, euro sign, etc.).</li>
     * </ol>
     * Returns null if no repair produces clean text.
     */
    private static String repairEncoding(String text) {
        if (text.indexOf(REPLACEMENT_CHAR) >= 0) {
            return null;
        }

        try {
            byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
            String repaired = new String(bytes, StandardCharsets.UTF_8);
            if (repaired.indexOf(REPLACEMENT_CHAR) < 0
                    && !MOJIBAKE_PATTERN.matcher(repaired).find()) {
                return repaired;
            }
        } catch (Exception ignored) {}

        return null;
    }

    /**
     * Strips U+FFFD replacement characters from text so that the
     * remaining content is still searchable. E.g. "Meldebeh�rde"
     * becomes "Meldebehrde", which still matches prefix "meldebeh".
     */
    private static String stripEncodingArtifacts(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != REPLACEMENT_CHAR) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------------
    // Search (synchronous)
    // ------------------------------------------------------------------------

    /**
     * Searches for files matching the query text. By default, deleted
     * files are excluded from results.
     *
     * @param queryText  the user's search query
     * @param maxResults maximum number of results to return
     * @return matching FileInfo objects (non-deleted only)
     */
    public List<FileInfo> searchFiles(String queryText, int maxResults) {
        FileInfoCriteria criteria = new FileInfoCriteria();
        criteria.addKeyWord(queryText);
        criteria.setMaxResults(maxResults);
        return doSearch(criteria);
    }

    /**
     * Searches for files matching the given {@link FileInfoCriteria}.
     * All filtering (keywords, deleted, directory path, extension,
     * modifiedBy) is performed by Lucene in a single query.
     *
     * @param criteria the search criteria
     * @return matching FileInfo objects
     */
    public List<FileInfo> searchFiles(FileInfoCriteria criteria) {
        Reject.ifNull(criteria, "FileInfoCriteria");
        return doSearch(criteria);
    }

    /**
     * Suggests indexed values of a field, optionally restricted to those starting with the given prefix.
     * <p>
     * PFS-5653: term enumeration is bounded by {@link #SUGGEST_MAX_TERMS} per field. Without that cap a
     * single keystroke could walk every distinct term of every folder index - the suggest endpoint is called
     * while the user is typing, so the work per call has to stay predictable.
     *
     * @return the matching values with the number of documents each appears in.
     */
    public Map<String, Integer> suggestTerms(String field, String prefix) {
        Map<String, Integer> counts = new HashMap<>();
        if (StringUtils.isBlank(field)) {
            return counts;
        }
        String pfx = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        if (!ensureOpen()) {
            return counts;
        }
        IndexSearcher searcher = null;
        try {
            searcher = searcherManager.acquire();
            IndexReader reader = searcher.getIndexReader();
            for (LeafReaderContext leaf : reader.leaves()) {
                Terms terms = leaf.reader().terms(field);
                if (terms == null) {
                    continue;
                }
                TermsEnum termsEnum = terms.iterator();
                if (!pfx.isEmpty() && termsEnum.seekCeil(new BytesRef(pfx)) == TermsEnum.SeekStatus.END) {
                    continue;
                }
                BytesRef term = pfx.isEmpty() ? termsEnum.next() : termsEnum.term();
                while (term != null) {
                    String value = term.utf8ToString();
                    if (!pfx.isEmpty() && !value.startsWith(pfx)) {
                        break;
                    }
                    counts.merge(value, termsEnum.docFreq(), Integer::sum);
                    if (counts.size() >= SUGGEST_MAX_TERMS) {
                        if (isFine()) {
                            logFine(folder + ": Term suggest for field '" + field + "' capped at "
                                    + SUGGEST_MAX_TERMS + " terms, prefix '" + pfx + "'");
                        }
                        return counts;
                    }
                    term = termsEnum.next();
                }
            }
        } catch (Exception e) {
            logWarning(folder + ": Term suggest failed for field '" + field + "': " + e.getMessage());
        } finally {
            if (searcher != null) {
                try {
                    searcherManager.release(searcher);
                } catch (IOException e) {
                    logWarning(folder + ": Failed to release searcher: " + e.getMessage());
                }
            }
        }
        return counts;
    }

    /**
     * Maps a requested order onto the docValues field that carries it. The accepted spellings live in
     * {@link FileInfoCriteria.SortField}, so this is only about which field to read.
     */
    private static Sort buildSort(FileInfoCriteria.SortField sortField, boolean descending) {
        if (sortField == null) {
            return null;
        }
        switch (sortField) {
            case DATE:
                return new Sort(new SortField("modifiedDate", SortField.Type.LONG, descending));
            case SIZE:
                return new Sort(new SortField("size", SortField.Type.LONG, descending));
            case NAME:
                return new Sort(new SortField("nameSort", SortField.Type.STRING, descending));
            default:
                return null;
        }
    }

    /**
     * PFC-3635: the terms the index holds for a piece of text, lower cased and in order - what
     * {@link #QUERY_ANALYZER} makes of it. Empty when the text carries no letter or digit.
     */
    static List<String> indexTerms(String text) {
        List<String> terms = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return terms;
        }
        try (TokenStream stream = QUERY_ANALYZER.tokenStream(null, text)) {
            CharTermAttribute term = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken()) {
                terms.add(term.toString());
            }
            stream.end();
        } catch (IOException e) {
            throw new IllegalStateException("Search text could not be tokenized: " + text, e);
        }
        return terms;
    }

    /**
     * PFS-5653: the name: filter. Every word has to appear in the file name - exactly, as a prefix or
     * anywhere inside it - and nowhere else: unlike the keywords, this one never looks at the path, the
     * content or who changed the file. The value is cut into the terms the name was indexed as
     * ({@link #indexTerms}), so neither the punctuation of "!urgent!" nor the hyphen of "Faktura-2026" kills
     * the query.
     *
     * @return the query, or null if there is nothing to filter by.
     */
    private static Query fileNameQuery(String value) {
        /* No name: in the query means no value here, which is the normal case - every search that filters
         * by nothing asks this method. It used to fall out of indexTerms(null) as an empty list; since the
         * value is read directly, the absence has to be answered here. */
        if (StringUtils.isBlank(value)) {
            return null;
        }
        BooleanQuery.Builder allWords = new BooleanQuery.Builder();
        boolean any = false;
        for (String rawWord : value.toLowerCase(Locale.ROOT).trim().split("\\s+")) {
            /* A word with a star or a question mark in it is the pattern the user wrote and is asked as
             * it stands; the analyzer would throw those characters away with the rest of the
             * punctuation. Every other word keeps the three shapes name: always had. */
            if (isWildcardPattern(rawWord)) {
                BooleanQuery.Builder pattern = new BooleanQuery.Builder();
                for (String field : NAME_FIELDS) {
                    pattern.add(new WildcardQuery(new Term(field, rawWord)), BooleanClause.Occur.SHOULD);
                }
                pattern.setMinimumNumberShouldMatch(1);
                allWords.add(pattern.build(), BooleanClause.Occur.MUST);
                any = true;
                continue;
            }
            for (String token : indexTerms(rawWord)) {
                BooleanQuery.Builder word = new BooleanQuery.Builder();
                for (String field : NAME_FIELDS) {
                    word.add(new TermQuery(new Term(field, token)), BooleanClause.Occur.SHOULD);
                    word.add(new PrefixQuery(new Term(field, token)), BooleanClause.Occur.SHOULD);
                    word.add(new WildcardQuery(new Term(field, "*" + token + "*")), BooleanClause.Occur.SHOULD);
                }
                word.setMinimumNumberShouldMatch(1);
                allWords.add(word.build(), BooleanClause.Occur.MUST);
                any = true;
            }
        }
        return any ? allWords.build() : null;
    }

    /**
     * PFS-5653: the filters that match a name against analyzed fields - "modifiedby:" and "device:". Every
     * word of the value has to appear in one of the given fields, exactly or anywhere inside a term. Built
     * term by term ({@link #indexTerms}) because those fields are tokenized: a display name of two words
     * is stored as two terms, so a single term carrying the space between them would match nothing.
     *
     * @return the query, or null if the value holds no word to filter by.
     */
    private static Query wordsAnywhereIn(String value, String[] fields) {
        BooleanQuery.Builder allWords = new BooleanQuery.Builder();
        boolean any = false;
        for (String word : indexTerms(value)) {
            BooleanQuery.Builder oneWord = new BooleanQuery.Builder();
            for (String field : fields) {
                oneWord.add(new TermQuery(new Term(field, word)), BooleanClause.Occur.SHOULD);
                oneWord.add(new WildcardQuery(new Term(field, "*" + word + "*")), BooleanClause.Occur.SHOULD);
            }
            oneWord.setMinimumNumberShouldMatch(1);
            allWords.add(oneWord.build(), BooleanClause.Occur.MUST);
            any = true;
        }
        return any ? allWords.build() : null;
    }

    /**
     * Adds one MUST clause per active filter of the criteria. The keywords are not part of it: the caller
     * adds them on top, so the same filter query can be reused for the typo-tolerant second pass.
     */
    private static void addFilterClauses(BooleanQuery.Builder bqBuilder, FileInfoCriteria criteria) {
        if (!criteria.includeDeleted()) {
            bqBuilder.add(new TermQuery(new Term("deleted", "false")), BooleanClause.Occur.MUST);
        }

        if (criteria.getType() == FileInfoCriteria.Type.FILES_ONLY) {
            bqBuilder.add(new TermQuery(new Term("isDir", "false")), BooleanClause.Occur.MUST);
        } else if (criteria.getType() == FileInfoCriteria.Type.DIRECTORIES_ONLY) {
            bqBuilder.add(new TermQuery(new Term("isDir", "true")), BooleanClause.Occur.MUST);
        }

        String directory = criteria.getPath();
        if (directory != null && !directory.isEmpty() && !"/".equals(directory)) {
            String prefix = directory.endsWith("/") ? directory : directory + "/";
            bqBuilder.add(
                    new PrefixQuery(new Term("relativeNameExact", prefix.toLowerCase(Locale.ROOT))),
                    BooleanClause.Occur.MUST);
        }

        Query fileNameQuery = fileNameQuery(criteria.getFileName());
        if (fileNameQuery != null) {
            bqBuilder.add(fileNameQuery, BooleanClause.Occur.MUST);
        }

        if (!criteria.getExtensions().isEmpty()) {
            /* Any of the chosen extensions may match - "doc or pdf", the same way the categories combine. */
            BooleanQuery.Builder anyExtension = new BooleanQuery.Builder();
            for (String extension : criteria.getExtensions()) {
                anyExtension.add(new TermQuery(new Term("extensionExact", extension.toLowerCase(Locale.ROOT))),
                        BooleanClause.Occur.SHOULD);
            }
            anyExtension.setMinimumNumberShouldMatch(1);
            bqBuilder.add(anyExtension.build(), BooleanClause.Occur.MUST);
        }

        Query editorQuery = wordsAnywhereIn(criteria.getModifiedBy(), EDITOR_FIELDS);
        if (editorQuery != null) {
            bqBuilder.add(editorQuery, BooleanClause.Occur.MUST);
        }

        for (String tag : criteria.getTags()) {
            if (StringUtils.isNotBlank(tag)) {
                bqBuilder.add(
                        new TermQuery(new Term("tagsExact", tag.toLowerCase(Locale.ROOT).trim())),
                        BooleanClause.Occur.MUST);
            }
        }

        Date modifiedAfter = criteria.getModifiedAfter();
        Date modifiedBefore = criteria.getModifiedBefore();
        if (modifiedAfter != null || modifiedBefore != null) {
            /* The index stores the modification date as millis, so this is where a Date becomes a number. */
            long lower = modifiedAfter != null ? modifiedAfter.getTime() : Long.MIN_VALUE;
            long upper = modifiedBefore != null ? modifiedBefore.getTime() : Long.MAX_VALUE;
            bqBuilder.add(LongPoint.newRangeQuery("modifiedDate", lower, upper), BooleanClause.Occur.MUST);
        }

        Long minSize = criteria.getMinSize();
        Long maxSize = criteria.getMaxSize();
        if (minSize != null || maxSize != null) {
            long lower = minSize != null ? minSize : 0L;
            long upper = maxSize != null ? maxSize : Long.MAX_VALUE;
            bqBuilder.add(LongPoint.newRangeQuery("size", lower, upper), BooleanClause.Occur.MUST);
        }

        if (StringUtils.isNotBlank(criteria.getModifiedByAccountId())) {
            bqBuilder.add(new TermQuery(new Term("modifiedByAccountId", criteria.getModifiedByAccountId().trim())),
                    BooleanClause.Occur.MUST);
        }

        if (StringUtils.isNotBlank(criteria.getModifiedByDeviceId())) {
            bqBuilder.add(new TermQuery(new Term("modifiedByDeviceId", criteria.getModifiedByDeviceId().trim())),
                    BooleanClause.Occur.MUST);
        }

        Query deviceQuery = wordsAnywhereIn(criteria.getModifiedByDeviceName(), DEVICE_FIELDS);
        if (deviceQuery != null) {
            bqBuilder.add(deviceQuery, BooleanClause.Occur.MUST);
        }

        if (!criteria.getCategories().isEmpty()) {
            /* Any of the chosen categories may match - "images or documents", not both at once. */
            BooleanQuery.Builder anyCategory = new BooleanQuery.Builder();
            for (String category : criteria.getCategories()) {
                anyCategory.add(new TermQuery(new Term("category", category.toLowerCase(Locale.ROOT).trim())),
                        BooleanClause.Occur.SHOULD);
            }
            anyCategory.setMinimumNumberShouldMatch(1);
            bqBuilder.add(anyCategory.build(), BooleanClause.Occur.MUST);
        }
    }

    /**
     * Core search implementation. Builds a combined Lucene query that
     * handles all filtering in one pass:
     * <ul>
     *   <li><b>Keywords:</b> per-token exact / prefix / wildcard
     *       queries across searchable fields</li>
     *   <li><b>Deleted filter:</b> excluded unless the criteria ask for them</li>
     *   <li><b>Directory:</b> {@link PrefixQuery} on path (non-analyzed)</li>
     *   <li><b>Extension:</b> exact {@link TermQuery} on extensionExact (non-analyzed)</li>
     *   <li><b>ModifiedBy:</b> {@link WildcardQuery} on the modifiedBy
     *       field (display name, username, device nick)</li>
     * </ul>
     * {@code TopDocs} returned by Lucene contains the final matching
     * items, which are then converted to FileInfo instances.
     *
     * @param criteria everything the search needs - keywords, filters, order and result cap. An empty
     *                 instance means "no restriction"; the cap falls back to {@link #DEFAULT_MAX_RESULTS}.
     * @return matching FileInfo objects
     */
    private List<FileInfo> doSearch(FileInfoCriteria criteria) {
        String queryText = String.join(" ", criteria.getKeyWords());
        int maxResults = criteria.getMaxResults() > 0 ? criteria.getMaxResults() : DEFAULT_MAX_RESULTS;
        Sort sort = buildSort(criteria.getSortField(), criteria.isSortDescending());

        List<FileInfo> results = new ArrayList<>();
        boolean hasKeywords = StringUtils.isNotBlank(queryText);
        if (!ensureOpen()) {
            return results;
        }

        IndexSearcher searcher = null;
        try {
            searcher = searcherManager.acquire();

            BooleanQuery.Builder bqBuilder = new BooleanQuery.Builder();
            addFilterClauses(bqBuilder, criteria);

            /* The filter clauses are built once; the keyword part is added on top, so the query can be
             * repeated with typo tolerance without rebuilding the filters. */
            Query filterQuery = bqBuilder.build();
            Query contentQuery = hasKeywords ? buildQuery(queryText, false, false) : null;
            TopDocs topDocs = search(searcher, withContent(filterQuery, contentQuery), maxResults, sort);

            if (isFine()) {
                logFine(folder + ": Found " + topDocs.totalHits + " for query '" + queryText + "'");
            }

            /* PFS-5863: a word INSIDE a word - "rechnung" in "Jahresrechnung" - is a wildcard query, and
             * a wildcard walks the term dictionary of the index it is asked of. Asked of every folder of
             * a server that carries thousands of them, that was the bulk of the time: a search of three
             * words took 7.1 s, the same search without the wildcards 1.8 s, and a plain term query over
             * the very same indexes 0.6 s. So it waits for a folder that found nothing without it - the
             * same place the typo tolerance waits. */
            /* What ran last, so that no round repeats the query of the round before it: a query of short
             * words gets no fuzzy clause and a query of long ones no wildcard, and either way the next
             * round would otherwise rebuild the very query that just came back empty. */
            Query lastQuery = contentQuery;
            if (topDocs.scoreDocs.length == 0 && contentQuery != null) {
                Query infixQuery = buildQuery(queryText, true, false);
                if (infixQuery != null && !infixQuery.equals(lastQuery)) {
                    lastQuery = infixQuery;
                    topDocs = search(searcher, withContent(filterQuery, infixQuery), maxResults, sort);
                    if (isFine()) {
                        logFine(folder + ": Infix fallback found " + topDocs.totalHits
                                + " for query '" + queryText + "'");
                    }
                }
            }

            /* PFS-5653: typo tolerance costs a FuzzyQuery per token and field and drags in near-misses, so
             * it is a fallback only - a query that found something is never re-run fuzzily. */
            if (topDocs.scoreDocs.length == 0 && contentQuery != null && isFuzzySearchEnabled()) {
                Query fuzzyQuery = buildQuery(queryText, true, true);
                /* Only a token of four characters or more gets a fuzzy clause (addTokenQueries), so a
                 * short query builds the very query that just ran - and running it again is the one
                 * thing this fallback must not do. A folder that finds nothing is the normal case on a
                 * server carrying thousands of folder indexes: the round runs in nearly all of them,
                 * and a search for "QA" paid it in every single one. */
                if (fuzzyQuery != null && !fuzzyQuery.equals(lastQuery)) {
                    topDocs = search(searcher, withContent(filterQuery, fuzzyQuery), maxResults, sort);
                    if (isFine()) {
                        logFine(folder + ": Fuzzy fallback found " + topDocs.totalHits
                                + " for query '" + queryText + "'");
                    }
                }
            }

            for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
                Document doc = searcher.storedFields().document(scoreDoc.doc);
                String relativeName = doc.get("relativeName");
                if (relativeName == null) continue;

                FileInfo lookup = FileInfoFactory.lookupInstance(folder.getInfo(), relativeName);
                FileInfo fileInfo = folder.getFile(lookup);
                if (fileInfo != null) {
                    results.add(fileInfo);
                }
            }
        } catch (Exception e) {
            logWarning(folder + ": Lucene search failed for '" + queryText + "': " + e.getMessage());
        } finally {
            if (searcher != null) {
                try {
                    searcherManager.release(searcher);
                } catch (IOException e) {
                    logWarning(folder + ": Failed to release searcher: " + e.getMessage());
                }
            }
        }
        return results;
    }

    private static TopDocs search(IndexSearcher searcher, Query query, int maxResults, Sort sort)
            throws IOException
    {
        return sort != null ? searcher.search(query, maxResults, sort) : searcher.search(query, maxResults);
    }

    /** Combines the filter clauses with the keyword part, which may be absent. */
    private static Query withContent(Query filterQuery, Query contentQuery) {
        if (contentQuery == null) {
            return filterQuery;
        }
        BooleanQuery.Builder builder = new BooleanQuery.Builder();
        for (BooleanClause clause : ((BooleanQuery) filterQuery).clauses()) {
            builder.add(clause);
        }
        builder.add(contentQuery, BooleanClause.Occur.MUST);
        return builder.build();
    }

    private boolean isFuzzySearchEnabled() {
        return ConfigurationEntry.SEARCH_INDEX_FUZZY_ENABLED.getValueBoolean(getController());
    }

    /**
     * Builds a Lucene query from user input. Every word is cut into the terms the index holds
     * ({@link #indexTerms}), and for each term a per-field disjunction of exact / prefix / wildcard queries
     * is created, boosted to prefer exact matches. All terms are combined with AND semantics.
     *
     * PFC-3635: the cutting is what makes "Faktura-2026" find "Test-Faktura-2026.pdf" - the index never
     * held a term with the hyphen in it. PFS-5306: it also drops a trailing dot ("29.7.") the way the index
     * did, so the dot no longer asks for a term that was never stored.
     *
     * @param fuzzy whether the tokens may also match with 1-2 edits (typo tolerance). Only set for the
     *              fallback pass, see {@link #isFuzzySearchEnabled()}.
     * @return the composed query, or null if input is empty after
     *         sanitization
     */
    private Query buildQuery(String queryText, boolean infix, boolean fuzzy) {
        List<String> phrases = extractPhrases(queryText);

        String sanitized = queryText.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}\\s._\\-*?]", " ")
                .replaceAll("\\s+", " ")
                .trim();

        if (sanitized.isEmpty() && phrases.isEmpty()) return null;

        String[] tokens = sanitized.isEmpty() ? new String[0] : sanitized.split("\\s+");
        BooleanQuery.Builder allTokens = new BooleanQuery.Builder();
        boolean hasPositive = false;

        for (String rawToken : tokens) {
            String token = rawToken;

            boolean negated = false;
            while (token.startsWith("-")) {
                negated = true;
                token = token.substring(1);
            }
            if (isWildcardPattern(token)) {
                /* The pattern the user wrote, taken as it stands: a word inside a word is not searched
                 * for by default any more - it costs an automaton per index, see doSearch - but somebody
                 * who types the star is asking for exactly that, and gets it in the first round. Name and
                 * path only, the fields the automatic wildcard uses as well; over the full text a pattern
                 * would walk the entire term dictionary of every index. */
                BooleanQuery.Builder pattern = new BooleanQuery.Builder();
                for (String field : INFIX_WILDCARD_FIELDS) {
                    pattern.add(new WildcardQuery(new Term(field, token)), BooleanClause.Occur.SHOULD);
                }
                pattern.setMinimumNumberShouldMatch(1);
                if (negated) {
                    allTokens.add(pattern.build(), BooleanClause.Occur.MUST_NOT);
                } else {
                    allTokens.add(pattern.build(), BooleanClause.Occur.MUST);
                    hasPositive = true;
                }
                continue;
            }

            List<String> terms = indexTerms(token);
            if (terms.isEmpty()) {
                continue;
            }

            if (negated) {
                // A negated word excludes the files that carry every term of it - "-faktura-2026" drops
                // "Test-Faktura-2026.pdf" but keeps "Faktura 2025.pdf".
                BooleanQuery.Builder exclusion = new BooleanQuery.Builder();
                for (String term : terms) {
                    BooleanQuery.Builder oneTerm = new BooleanQuery.Builder();
                    /* An exclusion is exhaustive, in every round: a file somebody asked to be rid of must
                     * not come back because the word sat inside another one - "-annual" drops
                     * "Report_Annual.pdf". The wildcard costs an automaton per index here too, but only
                     * when a minus was typed, and then it is the point of the query. */
                    addTokenQueries(oneTerm, term, 1.0f, 1.0f, 1.0f, true, false);
                    oneTerm.setMinimumNumberShouldMatch(1);
                    exclusion.add(oneTerm.build(), BooleanClause.Occur.MUST);
                }
                allTokens.add(exclusion.build(), BooleanClause.Occur.MUST_NOT);
                continue;
            }

            for (String term : terms) {
                BooleanQuery.Builder fieldDisjunction = new BooleanQuery.Builder();

                addTokenQueries(fieldDisjunction, term, 3.0f, 2.0f, 1.0f, infix, fuzzy);

                String folded = foldAccents(term);
                if (!folded.equals(term) && !folded.isEmpty()) {
                    addTokenQueries(fieldDisjunction, folded, 1.5f, 1.0f, 0.5f, infix, false);
                }

                String stripped = stripAccents(term);
                if (!stripped.equals(term) && !stripped.equals(folded) && !stripped.isEmpty()) {
                    addTokenQueries(fieldDisjunction, stripped, 1.0f, 0.5f, 0.25f, infix, false);
                }

                fieldDisjunction.setMinimumNumberShouldMatch(1);
                allTokens.add(fieldDisjunction.build(), BooleanClause.Occur.MUST);
                hasPositive = true;
            }
        }

        for (String phrase : phrases) {
            Query phraseQuery = buildPhraseQuery(phrase);
            if (phraseQuery != null) {
                allTokens.add(phraseQuery, BooleanClause.Occur.MUST);
                hasPositive = true;
            }
        }

        BooleanQuery built = allTokens.build();
        if (hasPositive) {
            return built;
        }
        if (built.clauses().isEmpty()) {
            return null;
        }
        BooleanQuery.Builder wrapped = new BooleanQuery.Builder();
        wrapped.add(new MatchAllDocsQuery(), BooleanClause.Occur.MUST);
        for (BooleanClause clause : built.clauses()) {
            wrapped.add(clause);
        }
        return wrapped.build();
    }

    /**
     * PFS-5653: a quoted single word is an exact-match request just like a quoted sequence of words - it
     * used to be dropped, leaving the word to be matched by prefix, wildcard and typo tolerance instead,
     * i.e. the opposite of what the quotes asked for.
     */
    private static List<String> extractPhrases(String queryText) {
        List<String> phrases = new ArrayList<>();
        Matcher m = PHRASE_PATTERN.matcher(queryText);
        while (m.find()) {
            String phrase = m.group(1).trim().toLowerCase(Locale.ROOT);
            if (!phrase.isEmpty()) {
                phrases.add(phrase);
            }
        }
        return phrases;
    }

    /**
     * PFC-3635: the phrase is cut into index terms as well - a quoted "Faktura-2026" asks for the terms
     * "faktura" and "2026" next to each other, which is how the index stored that name.
     */
    private Query buildPhraseQuery(String phrase) {
        String pattern = phrase.toLowerCase(Locale.ROOT).trim();
        if (isWildcardPattern(pattern)) {
            /* A pattern in quotes is one pattern, spaces included - and the only field that holds a name
             * with its spaces as ONE term is relativeNameExact, the whole path of the file in lower case.
             * Cut into terms it would ask for words that carry a star, which the index never stored. */
            return new WildcardQuery(new Term("relativeNameExact", pattern));
        }
        List<String> words = indexTerms(phrase);
        if (words.isEmpty()) {
            return null;
        }
        BooleanQuery.Builder disjunction = new BooleanQuery.Builder();
        if (words.size() == 1) {
            /* A single quoted word has no word order to respect - it asks for the exact term, and it asks
             * it of every searchable field, not just the name/path/content ones a phrase can span. */
            for (String field : SEARCH_FIELDS) {
                disjunction.add(new TermQuery(new Term(field, words.get(0))), BooleanClause.Occur.SHOULD);
            }
            disjunction.setMinimumNumberShouldMatch(1);
            return disjunction.build();
        }
        for (String field : PHRASE_FIELDS) {
            PhraseQuery.Builder pb = new PhraseQuery.Builder();
            for (String word : words) {
                pb.add(new Term(field, word));
            }
            disjunction.add(pb.build(), BooleanClause.Occur.SHOULD);
        }
        /* A phrase that IS a tag says so exactly. The tags field carries every tag of a file in one
         * stream of words, where a phrase query can also span the end of one tag and the start of the
         * next; the exact term cannot, and it is the one a user quoting a tag means. */
        disjunction.add(new TermQuery(new Term("tagsExact", phrase.toLowerCase(Locale.ROOT).trim())),
                BooleanClause.Occur.SHOULD);
        disjunction.setMinimumNumberShouldMatch(1);
        return disjunction.build();
    }

    private void addTokenQueries(BooleanQuery.Builder builder,
                                 String token,
                                 float exactBoost, float prefixBoost,
                                 float wildcardBoost, boolean infix, boolean fuzzy) {
        for (String field : SEARCH_FIELDS) {
            builder.add(
                    new BoostQuery(new TermQuery(
                            new Term(field, token)), exactBoost),
                    BooleanClause.Occur.SHOULD);

            if (!CONTENT_FIELD.equals(field)) {
                builder.add(
                        new BoostQuery(new PrefixQuery(
                                new Term(field, token)), prefixBoost),
                        BooleanClause.Occur.SHOULD);
            }

            // PFS-5652: infix wildcard only on the name/path fields (see INFIX_WILDCARD_FIELDS). On the
            // full-text content field it would scan the whole term dictionary; on the other fields it just
            // adds automaton-compile cost for little benefit.
            if (infix && token.length() <= 12 && INFIX_WILDCARD_FIELDS.contains(field)) {
                builder.add(
                        new BoostQuery(new WildcardQuery(
                                new Term(field, "*" + token + "*")),
                                wildcardBoost),
                        BooleanClause.Occur.SHOULD);
            }

            if (fuzzy && token.length() >= 4 && INFIX_WILDCARD_FIELDS.contains(field)) {
                int maxEdits = token.length() >= 6 ? 2 : 1;
                builder.add(
                        new BoostQuery(new FuzzyQuery(
                                new Term(field, token), maxEdits),
                                wildcardBoost * 0.5f),
                        BooleanClause.Occur.SHOULD);
            }
        }
    }

    /**
     * Whether the user wrote a wildcard into this word themselves. Stars and question marks alone are
     * not one: that asks for every file there is, at the price of an automaton per index, and nobody
     * means it.
     */
    private static boolean isWildcardPattern(String token) {
        if (token.indexOf('*') < 0 && token.indexOf('?') < 0) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            if (Character.isLetterOrDigit(token.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Folds accented characters to their ASCII base letter.
     * E.g. ö -> o, ä -> a, é -> e.
     */
    private static String foldAccents(String s) {
        String decomposed = Normalizer.normalize(s, Normalizer.Form.NFD);
        return decomposed.replaceAll("\\p{M}", "");
    }

    private static String stripAccents(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------------
    // Commit helper
    // ------------------------------------------------------------------------

    private void throttleExtraction() throws InterruptedException {
        long throttleMs = ConfigurationEntry.SEARCH_INDEX_CONTENT_EXTRACT_THROTTLE_MS.getValueInt(getController());
        if (throttleMs > 0) {
            Thread.sleep(throttleMs);
        }
    }

    private boolean isCommitIntervalReached() {
        return System.currentTimeMillis() - lastCommitTime >= MIN_COMMIT_INTERVAL_MS;
    }

    private void commitAndRefresh() {
        if (writer == null || !writer.isOpen()) return;
        try {
            writer.commit();
            searcherManager.maybeRefreshBlocking();
            uncommittedCount.set(0);
            lastCommitTime = System.currentTimeMillis();
        } catch (AlreadyClosedException e) {
            // Expected when shutdown() closes the writer while the worker is
            // finishing its last file.
            if (isFine()) {
                logFine(folder + ": Commit skipped — index already closed");
            }
        } catch (NoSuchFileException e) {
            // Expected while a folder is being deleted: removeFolder takes the content away,
            // write.lock with it, and the final commit of shutdown() then finds nothing to commit
            // to. The index of a folder that is going away is worthless anyway - not a warning.
            if (isFine()) {
                logFine(folder + ": Commit skipped — index directory gone: " + e.getFile());
            }
        } catch (Exception e) {
            logWarning(folder + ": Commit failed: " + e);
        }
    }

    // ------------------------------------------------------------------------
    // Statistics
    // ------------------------------------------------------------------------

    /** @return the number of indexed entries, {@code -1} while the index is not open (or unreadable) */
    public int getIndexEntryCount() {
        SearcherManager sm = searcherManager;
        if (sm == null) {
            return -1;
        }
        try {
            IndexSearcher s = sm.acquire();
            try { return s.getIndexReader().numDocs(); }
            finally { sm.release(s); }
        } catch (Exception e) {
            return -1;
        }
    }

    /** Number of files waiting to be indexed. */
    public int getPendingCount() {
        return indexQueue.size();
    }

    /** Number of files waiting for content (Tika/OCR) extraction. */
    public int getContentPendingCount() {
        return contentQueue.size();
    }

    /**
     * Returns true while a full rebuild is in progress. Callers should
     * fall back to DAO-based search while this returns true, since the
     * index is incomplete.
     */
    public boolean isRebuilding() {
        return rebuilding.get();
    }

    // ------------------------------------------------------------------------
    // Shutdown
    // ------------------------------------------------------------------------

    /**
     * Waits up to {@link #SHUTDOWN_WORKER_WAIT_MS} for the background worker to notice
     * {@code closed} and exit. Called by {@link #shutdown()} after setting the flag.
     */
    private void awaitWorkerTermination() {
        Waiter waiter = new Waiter(SHUTDOWN_WORKER_WAIT_MS);
        try {
            while (workerRunning.get() && !waiter.isTimeout()) {
                waiter.waitABit();
            }
        } catch (Waiter.WaiterInterruptedException e) {
            // Interrupt flag is re-set by waitABit — just continue shutdown.
            return;
        }
        if (workerRunning.get() && isFine()) {
            logFine(folder + ": Index worker still busy after " + SHUTDOWN_WORKER_WAIT_MS
                    + " ms — continuing shutdown");
        }
    }

    public void shutdown() {
        shutdown(false);
    }

    /**
     * Tells the worker to stop, without waiting for it and without closing anything.
     * <p>
     * Lets a caller that is shutting many folders down signal all of them first, so the workers drain
     * side by side instead of one after another. The wait inside a single {@link #shutdown()} is up to
     * a second and a server holds thousands of folders, so the sequence outlived the patience of the
     * stop script: the process was killed mid-shutdown four times in one night, which costs whatever
     * the folder database had not persisted yet.
     */
    public void requestStop() {
        closed.set(true);
    }

    /**
     * @param discard the folder is being DELETED, so its index goes with it: nothing is waited for
     *                and nothing is written. The wait alone cost 120 ms per folder while an extraction
     *                was in flight - 7 ms with an idle worker - and a purge walks tens of thousands of
     *                folders, so a deletion right after a migration crawled while the OCR backlog was
     *                still being worked off. The final commit is just as pointless: it either writes an
     *                index nobody will read again, or it fails because removeFolder already took the
     *                files away ("Commit failed: NoSuchFileException ... write.lock").
     */
    public void shutdown(boolean discard) {
        // The gate is its own flag: `closed` is the stop signal and may already be set by
        // requestStop(), which must not make the shutdown body skip itself.
        if (!shutdownStarted.compareAndSet(false, true)) return;
        closed.set(true);
        if (isFine()) {
            logFine(folder + (discard ? ": Discarding index..." : ": Shutting down..."));
        }

        // Let the background worker finish the file it is currently extracting.
        // It only checks closed between files — proceeding immediately would
        // close the IndexWriter under it, and callers removing the folder would
        // start deleting files it is still reading (Tika: "InputStream must
        // have > 0 bytes"). Discarding accepts exactly that: the worker fails on a file that is
        // being deleted anyway, and its log stays quiet because closed is set (workerLoop).
        if (!discard) {
            awaitWorkerTermination();
        }

        // Do NOT drain the backlog through Tika here — that can block shutdown
        // for minutes. Discard the queues; if anything was still pending,
        // delete the meta file so isRebuildRequired() schedules a full
        // background rebuild on next start.
        int pending = indexQueue.size() + contentQueue.size();
        indexQueue.clear();
        contentQueue.clear();
        /* Set only when the meta file is really gone: that file IS the rebuild order, and if it
         * survives, the next start reads this index instead of rebuilding it - so it had better
         * be committed. */
        boolean rebuildScheduled = false;
        if (!discard && pending > 0) {
            try {
                Files.deleteIfExists(indexPath.resolve(META_FILE_NAME));
                rebuildScheduled = true;
            } catch (IOException e) {
                logWarning(folder + ": Failed to delete index meta: " + e);
            }
            // FINE: with a short mount life (folders.mount.keep.seconds) this is the normal end of an
            // index whose worker had not caught up yet - one line per unmount is noise at INFO.
            if (isFine()) {
                logFine(folder + ": " + pending + " file(s) still queued at shutdown"
                        + " — full index rebuild scheduled for next start");
            }
        }

        /* An index the next start throws away is not worth two fsyncs. commitAndRefresh() is one
         * and writer.close() is another, and both of them write an index that the rebuild will
         * overwrite - the same reasoning the discard path already follows. the test system holds 7 425
         * interrupted subfolders after a migration, each of them an index of its own, and closing
         * them took 63 of the 70 seconds its shutdown lasted. */
        /* PFC-3536: the directory may be gone - deleted with the share it belonged to - and then there is
         * nothing to commit into and no lock file left that anyone could wait for. */
        boolean directoryGone = Files.notExists(indexPath);
        boolean throwingAway = discard || rebuildScheduled || directoryGone;

        if (!throwingAway) {
            commitAndRefresh();
        }
        // Never opened: nothing to close, nothing to commit or throw away.
        SearcherManager sm = searcherManager;
        IndexWriter w = writer;
        if (sm != null) {
            try { sm.close(); }
            catch (Exception e) { logWarning(folder + ": Unable to close the index searcher. " + e); }
        }
        // rollback(), not close(): closing an IndexWriter COMMITS. There is nothing to commit for
        // an index that is being thrown away.
        if (w != null) {
            /* Said out loud: the writer holds the Lucene lock, so a close that fails costs this folder
             * its index for the rest of the process - every later manager finds the lock taken. It was
             * swallowed here, which is why that state had no explanation. */
            try { if (throwingAway) { w.rollback(); } else { w.close(); } }
            catch (Exception e) {
                if (directoryGone) {
                    logFine(folder + ": Index directory gone before the writer was released: " + indexPath);
                } else {
                    logWarning(folder + ": Unable to release the index writer at " + indexPath
                        + " - the lock stays held until this process ends. " + e);
                }
            }
        }

        /* Out of the map only now. Removing first left a manager holding the lock while nobody could
         * name it: the next one for this folder found the index taken and reported an unknown holder.
         * remove(key, value) leaves a manager alone that has taken the path over in the meantime. */
        OPEN_INDEXES.remove(indexPath, this);

        if (isFine()) {
            logFine(folder + ": Shutdown complete");
        }
    }

    // ------------------------------------------------------------------------
    // Utility
    // ------------------------------------------------------------------------

    private String buildDocId(FileInfo fileInfo) {
        Reject.ifNull(fileInfo, "FileInfo");
        return folder.getId() + ":" + fileInfo.getRelativeName();
    }

    private static Collection<FileInfo> safe(Collection<FileInfo> c) {
        return c != null ? c : Collections.emptyList();
    }
}
