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
 *
 */

package de.dal33t.powerfolder.search;

import de.dal33t.powerfolder.util.logging.Loggable;
import de.dal33t.powerfolder.util.os.OSUtil;
import net.sourceforge.tess4j.Tesseract;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import java.awt.image.BufferedImage;
import javax.imageio.IIOImage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Singleton wrapper around the Tesseract OCR engine.
 * <p>
 * Manages a pool of Tesseract instances so multiple folders can perform OCR
 * concurrently without serializing behind a single lock. The pool bounds how many
 * OCR runs go at once; every instance taken from it is used for one run and then
 * replaced by a fresh one (PFC-3626, see {@link #refillPool()}).
 * <p>
 * Automatically initializes based on PowerFolder's supported locales and
 * extracts bundled .traineddata files from /tesseract_ocr_trainingdata
 * in the JAR into a shared system temp directory. If no training data is
 * found, OCR is automatically disabled.
 * <p>
 * Configurable safety limit: a maximum file size for OCR input prevents
 * unbounded resource consumption on large files.
 */
public class TesseractOCR extends Loggable {

    // ------------------------------------------------------------------------
    // Static singleton handling
    // ------------------------------------------------------------------------

    private static volatile TesseractOCR INSTANCE;
    private static final Object LOCK = new Object();

    public static void initInstance(String localeCodes, int poolSize, long maxFileSizeMB) {
        if (INSTANCE == null) {
            synchronized (LOCK) {
                if (INSTANCE == null) {
                    INSTANCE = new TesseractOCR(localeCodes, poolSize, maxFileSizeMB);
                }
            }
        }
    }

    public static TesseractOCR getInstance() {
        return INSTANCE;
    }

    // ------------------------------------------------------------------------
    // Configuration
    // ------------------------------------------------------------------------

    private static final String CLASSPATH_TESSDATA_PATH = "/tesseract_ocr_trainingdata";
    private static final String TEMP_TESSDATA_DIRNAME = "powerfolder_tesseract_ocr_trainingdata";

    /**
     * Bundled OCR native libraries (under the platform lib dir, e.g.
     * {@code /lin64libs/}) extracted at startup by {@link #extractBundledOcrLibs()}.
     * Sourced from the JavaCPP-Presets builds and pinned to the lept4j/tess4j
     * versions on the classpath:
     * <ul>
     *   <li>{@code libleptonica.so.6} — leptonica 1.85.0 (matches lept4j-1.21.1);
     *       image codecs are statically linked in.</li>
     *   <li>{@code libtesseract.so.5.5} — tesseract 5.5.0 (matches tess4j-5.16.0);
     *       has RUNPATH=$ORIGIN and depends only on libleptonica.so.6.</li>
     * </ul>
     */
    private static final String[] OCR_LIBS = {
        "libleptonica.so.6",
        "libtesseract.so.5.5"
    };
    private static final String TEMP_OCR_LIBS_DIRNAME = "powerfolder_ocr_libs";

    private final long maxOcrFileSizeBytes;
    private final String languageConfig;
    private boolean ocrEnabled = true;

    /** Pool of Tesseract instances for concurrent access. */
    private final BlockingQueue<Tesseract> pool;

    /** Where the training data ended up, so a pooled instance can be rebuilt after a failure. */
    private volatile String tessdataDir;

    /**
     * Resolution the pages of a PDF are rendered at, and what Tesseract is told the image resolution
     * is ({@code user_defined_dpi}). ONE constant for both: the two used to be set apart from each
     * other, so the engine sized characters against a resolution the image did not have.
     */
    private static final int RENDER_DPI = 150;

    /**
     * Pages of a single PDF that are recognised. A scan is indexed to make it findable, and what makes
     * a document findable stands at its front; a 300-page scan would otherwise occupy an indexing
     * worker for the better part of an hour.
     */
    private static final int MAX_PAGES = 50;

    /** PFC-3626: pages per doOCR call - one native handle each, about 2 MB per grey page at 150 dpi. */
    private static final int PAGES_PER_RUN = 5;

    // ------------------------------------------------------------------------
    // Initialization
    // ------------------------------------------------------------------------

    private static final String[] LINUX_NATIVE_LIB_PATHS = {
            "/usr/lib/x86_64-linux-gnu",
            "/usr/lib64",
            "/usr/lib",
            "/usr/local/lib"
    };

    private TesseractOCR(String localeCodes, int poolSize, long maxFileSizeMB) {
        super();

        configureNativeLibraryPath();

        this.maxOcrFileSizeBytes = maxFileSizeMB * 1024 * 1024;
        this.languageConfig = resolveLanguageConfig(localeCodes);

        this.pool = new LinkedBlockingQueue<>(poolSize);

        if (!isNativeLibraryAvailable()) {
            logWarning("Tesseract/Leptonica native libraries not available — disabling OCR. "
                    + "Install with: apt-get install tesseract-ocr libleptonica-dev");
            this.ocrEnabled = false;
            return;
        }

        try {
            Path tessdataPath = prepareOrReuseTessdata();

            if (tessdataPath == null || !Files.exists(tessdataPath) || isDirEmpty(tessdataPath)) {
                logWarning("No OCR training data found — disabling OCR support.");
                this.ocrEnabled = false;
                return;
            }

            this.tessdataDir = tessdataPath.toString();
            // Create pooled Tesseract instances
            for (int i = 0; i < poolSize; i++) {
                pool.add(newInstance());
            }

            logInfo("Tesseract OCR initialized with " + poolSize + " pooled instances, languages: "
                    + languageConfig + ", maxFileSize: " + (maxOcrFileSizeBytes / (1024 * 1024)) + " MB");
        } catch (IOException e) {
            logSevere("OCR initialization failed: " + e.getMessage());
            this.ocrEnabled = false;
        }
    }

    // ------------------------------------------------------------------------
    // Tessdata extraction and management
    // ------------------------------------------------------------------------

    private Path prepareOrReuseTessdata() throws IOException {
        Path sysTemp = Paths.get(System.getProperty("java.io.tmpdir"));
        Path tessDir = sysTemp.resolve(TEMP_TESSDATA_DIRNAME);

        Files.createDirectories(tessDir);

        // Remove old traineddata files not in the current language config
        Set<String> configured = new HashSet<>(Arrays.asList(languageConfig.split("\\+")));
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(tessDir, "*.traineddata")) {
            for (Path existing : ds) {
                String name = existing.getFileName().toString().replace(".traineddata", "");
                if (!configured.contains(name)) {
                    Files.deleteIfExists(existing);
                    logFine("Removed unused tessdata: " + name);
                }
            }
        }

        int extracted = 0;
        for (String tessCode : languageConfig.split("\\+")) {
            String resourceName = CLASSPATH_TESSDATA_PATH + "/" + tessCode + ".traineddata";
            Path targetFile = tessDir.resolve(tessCode + ".traineddata");

            try (InputStream in = getClass().getResourceAsStream(resourceName)) {
                if (in != null) {
                    Files.copy(in, targetFile, StandardCopyOption.REPLACE_EXISTING);
                    extracted++;
                    logFiner("Prepared tessdata " + resourceName);
                } else if (!Files.exists(targetFile)) {
                    logWarning("No OCR training data found for language: " + tessCode);
                }
            } catch (IOException e) {
                logWarning("Failed to prepare tessdata for " + tessCode + ": " + e.getMessage());
            }
        }

        if (extracted == 0 && isDirEmpty(tessDir)) {
            logWarning("No tessdata resources found or extracted in " + tessDir);
            return null;
        }

        logFine("Tessdata ready in: " + tessDir.toAbsolutePath());
        return tessDir;
    }

    /**
     * Checks if a directory is empty, properly closing the directory stream
     * to avoid file-handle leaks.
     */
    private static boolean isDirEmpty(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.findAny().isEmpty();
        }
    }

    // ------------------------------------------------------------------------
    // OCR execution
    // ------------------------------------------------------------------------

    /**
     * Performs OCR on the given file, or returns null if OCR is disabled,
     * the file exceeds the size limit, or the operation times out.
     * <p>
     * Takes a Tesseract instance from the pool, performs OCR with it and puts a
     * fresh one back (PFC-3626). Runs inline on the calling thread (the indexing
     * thread pool).
     *
     * @param file path to the image or PDF
     * @return recognized text content, or null if OCR is disabled, skipped,
     *         or fails.
     */
    public String performOCR(Path file) {
        if (!ocrEnabled) {
            logFiner("OCR disabled — skipping " + file.getFileName());
            return null;
        }

        try {
            long fileSize = Files.size(file);
            if (fileSize > maxOcrFileSizeBytes) {
                logInfo("Skipping OCR for " + file + " — file size " + (fileSize / (1024 * 1024))
                        + " MB exceeds limit of " + (maxOcrFileSizeBytes / (1024 * 1024)) + " MB");
                return null;
            }
        } catch (IOException e) {
            logWarning("Cannot determine file size for " + file.getFileName() + ": " + e.getMessage());
            return null;
        }

        Tesseract tess = null;
        try {
            // Indexing is a background batch job — waiting is better than
            // permanently dropping the file's searchable content. With the pool
            // sized 1:1 to the indexing threads this only triggers if an OCR run
            // hangs for a full minute.
            tess = pool.poll(60, TimeUnit.SECONDS);
            if (tess == null) {
                logWarning("OCR pool exhausted — could not acquire Tesseract instance for " + file.getFileName());
                return null;
            }

            long start = System.currentTimeMillis();
            String result = isPdf(file) ? doOcrOnPdf(tess, file) : tess.doOCR(file.toFile());
            long elapsed = System.currentTimeMillis() - start;
            if (result != null && !result.isBlank()) {
                if (isFine()) {
                    logFine("OCR completed for " + file.getFileName() + " (" + result.length()
                            + " chars, " + elapsed + " ms)");
                }
            }
            return result;
        } catch (NoClassDefFoundError | UnsatisfiedLinkError | ExceptionInInitializerError e) {
            logSevere("Native OCR library not available (" + e.getMessage() + ") — disabling OCR permanently");
            ocrEnabled = false;
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logWarning("OCR interrupted for " + file.getFileName());
            return null;
        } catch (Exception e) {
            logFine("OCR failed for " + file.getFileName() + ": " + e.getMessage());
            return null;
        } finally {
            if (tess != null) {
                refillPool();
            }
        }
    }

    private static boolean isPdf(Path file) {
        String name = file.getFileName() == null
                ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".pdf");
    }

    /**
     * Renders the pages and hands Tesseract the image, instead of handing it the PDF.
     * <p>
     * Given a file, Tess4J takes a detour that costs far more than the recognition it leads to: it
     * renders every page with PDFBox, writes it out as a PNG - through the full deflate compression -
     * reads it back, converts it to TIFF and only then recognises. A thread dump of a client indexing
     * scans showed where that lands: of 58 minutes of CPU across 92 threads, 50 sat in the PNG
     * deflate and 3 in Tesseract. Compressing an image in order to unpack it again a moment later.
     * <p>
     * Rendering to grey rather than colour is deliberate: the engine works on grey anyway, and it is a
     * quarter of the memory per page - which matters when a client runs on a 2 GB heap.
     */
    private String doOcrOnPdf(Tesseract tess, Path file) throws Exception {
        StringBuilder text = new StringBuilder();
        try (PDDocument document = Loader.loadPDF(file.toFile())) {
            PDFRenderer renderer = new PDFRenderer(document);
            int pages = Math.min(document.getNumberOfPages(), MAX_PAGES);
            if (document.getNumberOfPages() > MAX_PAGES && isFine()) {
                logFine("OCR reads the first " + MAX_PAGES + " of " + document.getNumberOfPages()
                        + " pages of " + file.getFileName());
            }
            /* PFC-3626: a few pages per doOCR, each block on a fresh instance. The list variant creates the
             * native handle before its dispose-finally, so a fresh object cannot free an old handle; one
             * handle per block instead of per page saves loading the language models again and again. */
            Tesseract engine = tess;
            for (int first = 0; first < pages; first += PAGES_PER_RUN) {
                List<IIOImage> images = new ArrayList<>(PAGES_PER_RUN);
                try {
                    for (int page = first; page < Math.min(pages, first + PAGES_PER_RUN); page++) {
                        try {
                            images.add(new IIOImage(renderer.renderImageWithDPI(page, RENDER_DPI, ImageType.GRAY),
                                    null, null));
                        } catch (IOException e) {
                            // PF-1973: e.g. a JPEG 2000 image (no decoder shipped): skip the page, keep the rest
                            logFine(file.getFileName() + ": page " + (page + 1) + " not rendered for OCR: " + e);
                        }
                    }
                    if (images.isEmpty()) {
                        continue;
                    }
                    if (engine == null) {
                        engine = newInstance();
                        if (engine == null) {
                            break;
                        }
                    }
                    String blockText = engine.doOCR(images, null, null);
                    engine = null;
                    if (blockText != null && !blockText.isBlank()) {
                        text.append(blockText).append('\n');
                    }
                } finally {
                    for (IIOImage image : images) {
                        ((BufferedImage) image.getRenderedImage()).flush();
                    }
                }
            }
        }
        return text.length() == 0 ? null : text.toString();
    }

    /**
     * Builds a configured, not yet initialised instance. The native handle is only created when doOCR
     * runs, so this costs nothing until then.
     *
     * @return null when there is no training data, i.e. when OCR is not usable at all
     */
    private Tesseract newInstance() {
        String datapath = tessdataDir;
        if (datapath == null) {
            return null;
        }
        Tesseract tess = new Tesseract();
        tess.setDatapath(datapath);
        tess.setLanguage(languageConfig);
        tess.setOcrEngineMode(1);
        tess.setVariable("user_defined_dpi", String.valueOf(RENDER_DPI));
        tess.setVariable("debug_file", OSUtil.isWindowsSystem() ? "NUL" : "/dev/null");
        return tess;
    }

    /**
     * A used instance is never put back. It is dropped and the pool is refilled with a fresh one.
     * <p>
     * {@code Tesseract.dispose()} calls {@code TessBaseAPIDelete} and then leaves the handle field
     * pointing at the memory it just freed; only {@code init()} ever replaces it. In
     * {@code doOCR(File, List)} the {@code finally} that calls {@code dispose()} also covers the image
     * loading that runs BEFORE {@code init()}. So when a file cannot be decoded - a truncated TIFF, a
     * JPEG that is not one - the handle of the PREVIOUS run is freed a second time. On a fresh object
     * that field is null and the same {@code dispose()} does nothing, which is why only a reused
     * instance can die this way, and why it is the second use that dies and not the failing first one.
     * <p>
     * A double free is not an exception one can catch: it is the SIGSEGV in TessBaseAPIDelete of the
     * crash file of 2026-07-10, and it takes the whole server down. Reusing a Tesseract object saves
     * nothing in return - the native handle is built inside doOCR and destroyed before it returns, so
     * an unused instance is a few strings.
     * <p>
     * If no replacement can be built the pool simply gets smaller. Less OCR is the better outcome: a
     * pool that runs empty logs "pool exhausted" and skips the content, an instance that kills the
     * process takes everything with it.
     */
    private void refillPool() {
        if (!ocrEnabled) {
            return;
        }
        Tesseract fresh = newInstance();
        if (fresh != null) {
            pool.offer(fresh);
        } else {
            logWarning("A Tesseract instance could not be replaced - the OCR pool holds "
                    + pool.size() + " instance(s) now");
        }
    }

    // ------------------------------------------------------------------------
    // Native library path and detection
    // ------------------------------------------------------------------------

    private void configureNativeLibraryPath() {
        if (OSUtil.isWindowsSystem()) {
            // tess4j/lept4j ship their Windows natives inside the jars.
            return;
        }
        StringBuilder sb = new StringBuilder(
            System.getProperty("jna.library.path", ""));

        // Prefer the OCR native libraries we bundle ourselves. They are built
        // against the Leptonica/Tesseract versions that match lept4j/tess4j on
        // the classpath, so JNA binds them instead of an incompatible system
        // libleptonica.so that may be missing symbols (e.g.
        // pixBackgroundNormTo1MinMax on Leptonica < 1.83).
        Path bundledDir = extractBundledOcrLibs();
        if (bundledDir != null) {
            prependPath(sb, bundledDir.toString());
            logFine("Using bundled OCR native libraries from " + bundledDir);
        }

        // Fall back to the usual system locations — used when no bundled libs
        // are present (e.g. tesseract-ocr installed via the package manager).
        for (String candidate : LINUX_NATIVE_LIB_PATHS) {
            if (Files.isDirectory(Paths.get(candidate))) {
                appendPath(sb, candidate);
            }
        }

        if (sb.length() > 0) {
            System.setProperty("jna.library.path", sb.toString());
            logFine("Set jna.library.path=" + sb);
        }
    }

    private static void prependPath(StringBuilder sb, String dir) {
        if (sb.length() > 0) {
            sb.insert(0, dir + java.io.File.pathSeparator);
        } else {
            sb.append(dir);
        }
    }

    private static void appendPath(StringBuilder sb, String dir) {
        if (sb.length() > 0) {
            sb.append(java.io.File.pathSeparator);
        }
        sb.append(dir);
    }

    /**
     * Reduces a versioned Linux shared-object name to its plain name, e.g.
     * {@code libleptonica.so.6} or {@code libtesseract.so.5.5} ->
     * {@code libleptonica.so} / {@code libtesseract.so}. Returns {@code null}
     * if the name does not contain a {@code .so} segment.
     */
    private static String toPlainSoName(String name) {
        int idx = name.indexOf(".so");
        if (idx < 0) {
            return null;
        }
        return name.substring(0, idx + ".so".length());
    }

    /**
     * Extracts the bundled OCR native libraries ({@link #OCR_LIBS}, under the
     * platform lib dir) into a single temp directory, so JNA — and the dynamic
     * linker resolving each library's $ORIGIN-relative dependencies — can find
     * them together.
     *
     * @return the directory the libraries were extracted to, or {@code null}
     *         if no bundled libraries are present or extraction failed.
     */
    private Path extractBundledOcrLibs() {
        String libDir = OSUtil.is64BitPlatform() ? "lin64libs" : "lin32libs";

        try {
            Path targetDir = Paths.get(System.getProperty("java.io.tmpdir"))
                .resolve(TEMP_OCR_LIBS_DIRNAME);
            Files.createDirectories(targetDir);

            int extracted = 0;
            for (String name : OCR_LIBS) {
                String res = "/" + libDir + "/" + name;
                try (InputStream in = getClass().getResourceAsStream(res)) {
                    if (in == null) {
                        logWarning("Bundled OCR library listed in manifest but "
                            + "missing from jar: " + res);
                        continue;
                    }
                    Path target = targetDir.resolve(name);
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                    extracted++;

                    // Materialize a plain-name alias (libfoo.so.6.5 -> libfoo.so)
                    // so JNA's library-name lookup resolves regardless of the
                    // version suffix. The versioned file is kept too, so each
                    // library's $ORIGIN-relative NEEDED entry still resolves.
                    String plain = toPlainSoName(name);
                    if (plain != null && !plain.equals(name)) {
                        Files.copy(target, targetDir.resolve(plain),
                            StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }

            if (extracted == 0) {
                return null;
            }
            logFine("Extracted " + extracted
                + " bundled OCR native libraries to " + targetDir);
            return targetDir;
        } catch (IOException e) {
            logWarning("Failed to extract bundled OCR native libraries: "
                + e.getMessage());
            return null;
        }
    }

    private boolean isNativeLibraryAvailable() {
        try {
            Class.forName("net.sourceforge.lept4j.Leptonica1");
            return true;
        } catch (NoClassDefFoundError | UnsatisfiedLinkError | ExceptionInInitializerError e) {
            logWarning("Leptonica native library check failed: " + e.getMessage());
            return false;
        } catch (ClassNotFoundException e) {
            logWarning("lept4j not on classpath: " + e.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------------
    // Accessors
    // ------------------------------------------------------------------------

    public boolean isOcrEnabled() {
        return ocrEnabled;
    }

    public String getLanguageConfig() {
        return languageConfig;
    }

    // ------------------------------------------------------------------------
    // Shutdown
    // ------------------------------------------------------------------------

    public void shutdown() {
        pool.clear();
        synchronized (LOCK) {
            INSTANCE = null;
        }
        logFine("TesseractOCR shut down.");
    }

    // ------------------------------------------------------------------------
    // Language mapping
    // ------------------------------------------------------------------------

    private static final String PRESET_FAST = "en,de";
    private static final String PRESET_EUROPE = "en,de,fr,es,it,pt,tr,ar,zh,ru";
    private static final String PRESET_ALL =
            "en,de,fr,es,it,pt,nl,pl,ru,tr,sv,no,da,fi,hu,cs,sk,sl,ro,bg,"
                    + "el,uk,sr,hr,bs,lt,lv,et,ar,fa,he,zh,ja,ko,vi,id,ms,hi,th,ga,mt";

    /**
     * PFC-3626: the Tesseract language string ("eng+deu") of a configured value, also when the engine is not
     * built yet - the index metadata compares it to find added languages.
     */
    static String resolveLanguageConfig(String input) {
        String resolved;
        switch (input.trim().toLowerCase(Locale.ROOT)) {
            case "fast": resolved = PRESET_FAST; break;
            case "europe": resolved = PRESET_EUROPE; break;
            case "all": resolved = PRESET_ALL; break;
            default: resolved = input;
        }
        return Arrays.stream(resolved.split("[,;+\\s]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> mapToTesseractLangCode(s.toLowerCase(Locale.ROOT)))
                .distinct()
                .collect(java.util.stream.Collectors.joining("+"));
    }

    private static String mapToTesseractLangCode(String lang) {
        switch (lang) {
            case "en": return "eng";
            case "de": return "deu";
            case "fr": return "fra";
            case "it": return "ita";
            case "es": return "spa";
            case "pt": return "por";
            case "nl": return "nld";
            case "pl": return "pol";
            case "ru": return "rus";
            case "tr": return "tur";
            case "sv": return "swe";
            case "no": return "nor";
            case "da": return "dan";
            case "fi": return "fin";
            case "hu": return "hun";
            case "cs": return "ces";
            case "sk": return "slk";
            case "sl": return "slv";
            case "ro": return "ron";
            case "bg": return "bul";
            case "el": return "ell";
            case "uk": return "ukr";
            case "sr": return "srp";
            case "hr": return "hrv";
            case "bs": return "bos";
            case "lt": return "lit";
            case "lv": return "lav";
            case "et": return "est";
            case "ar": return "ara";
            case "fa": return "fas";
            case "he": case "iw": return "heb";
            case "zh": return "chi_sim";
            case "ja": return "jpn";
            case "ko": return "kor";
            case "vi": return "vie";
            case "id": case "in": return "ind";
            case "ms": return "msa";
            case "hi": return "hin";
            case "th": return "tha";
            case "ga": return "gle";
            case "mt": return "mlt";
            default: return lang;
        }
    }
}
