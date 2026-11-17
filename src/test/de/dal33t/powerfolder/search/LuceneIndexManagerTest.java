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
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.disk.SyncProfile;
import de.dal33t.powerfolder.disk.dao.FileInfoCriteria;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.light.FileInfoFactory;
import de.dal33t.powerfolder.util.test.Condition;
import de.dal33t.powerfolder.util.test.ControllerTestCase;
import de.dal33t.powerfolder.util.test.TestHelper;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Date;
import java.util.List;
import java.util.Map;

public class LuceneIndexManagerTest extends ControllerTestCase {

    @BeforeEach
    @Override
    protected void setUp() throws Exception {
        System.setProperty("powerfolder.index.startupDelayMs", "0");
        System.setProperty("powerfolder.index.minCommitIntervalMs", "0");
        super.setUp();
        ConfigurationEntry.SEARCH_INDEX_ENABLED.setValue(getController(), true);
        ConfigurationEntry.SEARCH_INDEX_CONTENT_EXTRACTION_ENABLED.setValue(getController(), false);
        ConfigurationEntry.SEARCH_INDEX_OCR_ENABLED.setValue(getController(), false);
        setupTestFolder(SyncProfile.HOST_FILES);
    }

    private LuceneIndexManager getIndexManager() {
        return getFolder().getSearchIndexManager();
    }

    private void indexAndWait() {
        int expectedCount = getFolder().getKnownFiles().size();
        LuceneIndexManager im = getIndexManager();
        im.indexFiles(getFolder().getKnownFiles());
        TestHelper.waitForCondition(30, new Condition() {
            @Override
            public boolean reached() {
                return im.getIndexEntryCount() >= expectedCount;
            }
        });
    }

    // -----------------------------------------------------------------------
    // Basic indexing + search
    // -----------------------------------------------------------------------

    @Test
    public void testIndexAndSearchByFilename() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Report_2024.pdf");
        scanFolder(folder);
        assertEquals(1, folder.getKnownFiles().size());

        indexAndWait();

        List<FileInfo> results = getIndexManager().searchFiles("report", 10);
        assertEquals(1, results.size());
        assertEquals("Report_2024.pdf", results.get(0).getFilenameOnly());
    }

    /**
     * INT-1971: The bundled Tika reads the body of a PDF, an HTML and a text file - a word that is only in the body
     * finds the file.
     */
    @Test
    public void testBodyOfPdfHtmlAndTextIsSearchable() throws Exception {
        ConfigurationEntry.SEARCH_INDEX_CONTENT_EXTRACTION_ENABLED.setValue(getController(), true);
        Folder folder = getFolder();
        Path base = folder.getLocalBase();
        Files.writeString(base.resolve("notes.txt"), "Kontrollprogramm plainbodyword", StandardCharsets.UTF_8);
        Files.writeString(base.resolve("page.html"), "<html><body><p>Seite htmlbodyword</p></body></html>",
            StandardCharsets.UTF_8);
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(pdf, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(50, 700);
                content.showText("Bericht pdfbodyword");
                content.endText();
            }
            pdf.save(base.resolve("report.pdf").toFile());
        }
        scanFolder(folder);
        assertEquals(3, folder.getKnownFiles().size());

        indexAndWait();

        assertFoundOnlyIn("plainbodyword", "notes.txt");
        assertFoundOnlyIn("htmlbodyword", "page.html");
        assertFoundOnlyIn("pdfbodyword", "report.pdf");
    }

    private void assertFoundOnlyIn(String word, String fileName) {
        List<FileInfo> results = getIndexManager().searchFiles(word, 10);
        assertEquals(1, results.size(), word + ": " + results);
        assertEquals(fileName, results.get(0).getFilenameOnly());
    }

    /**
     * PFS-5865: a value longer than a Lucene term may be - the tags the CMIS migration writes carry whole
     * documents, a pasted diagram among them - used to abort the write of the whole document, and the
     * file was not in the index at all: not even its name could be found. The tag is the case that bites,
     * because it is indexed as ONE term; a content field is cut into tokens by the analyzer anyway.
     */
    @Test
    public void testFileWithOneImmenseTagStaysSearchable() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Zoonosemonitoring.txt");
        scanFolder(folder);
        FileInfo fileInfo = folder.getKnownFiles().iterator().next();

        StringBuilder immense = new StringBuilder(40000);
        for (int i = 0; i < 40000; i++) {
            immense.append('x');
        }
        LuceneIndexManager index = getIndexManager();
        index.indexFiles(java.util.Collections.singletonList(
                FileInfoFactory.withTags(fileInfo, immense.toString())));
        TestHelper.waitForCondition(30, new Condition() {
            @Override
            public boolean reached() {
                return !index.searchFiles("Zoonosemonitoring", 10).isEmpty();
            }
        });

        assertEquals(1, index.searchFiles("Zoonosemonitoring", 10).size(), "The file must be in the index despite the immense tag");
        /* The write of the whole document used to be refused, which left the version before it standing -
         * so the file looked indexed while the tag had never arrived. The tag is what proves the document
         * went in: capped to a term the index accepts, and there. */
        Map<String, Integer> tagTerms = index.suggestTerms("tagsExact", "xxx");
        assertEquals(1, tagTerms.size(), "The tag must be in the index, cut to one term");
        assertEquals(8000, tagTerms.keySet().iterator().next().length(), "And cut, not stored whole");
    }

    /** PFS-5865: a long run is broken into terms, a value that is one term is cut. */
    @Test
    public void testTermLimit() throws Exception {
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < 20000; i++) {
            run.append('a');
        }
        String capped = LuceneIndexManager.text("head " + run + " tail");
        for (String token : capped.split("\s+")) {
            assertTrue(token.length() <= 8000, "No term beyond the limit: " + token.length());
        }
        assertTrue(capped.startsWith("head ") && capped.endsWith(" tail"), "The words around the run survive");
        assertEquals(20000 + "head".length() + "tail".length(), capped.replaceAll("\s+", "").length(), "Nothing is lost, only separated");

        assertEquals("short", LuceneIndexManager.text("short"), "A short value is untouched");
        assertNull(LuceneIndexManager.text(null));
        assertEquals(8000, LuceneIndexManager.term(run.toString()).length(), "A single term is cut, not split");
    }

    @Test
    public void testPrefixSearch() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Bestaetigung_des_Wohnungsgebers.pdf");
        scanFolder(folder);

        indexAndWait();

        assertTrue(getIndexManager().searchFiles("woh", 10).size() > 0,
                "Search for 'woh' should find the file");
        assertTrue(getIndexManager().searchFiles("bes", 10).size() > 0,
                "Search for 'bes' should find the file");
        assertTrue(getIndexManager().searchFiles("wohn", 10).size() > 0,
                "Search for 'wohn' should find the file");
    }

    @Test
    public void testSearchMultipleFiles() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Vertrag_Miete.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Vertrag_Kauf.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Rechnung_2024.pdf");
        scanFolder(folder);
        assertEquals(3, folder.getKnownFiles().size());

        indexAndWait();

        List<FileInfo> results = getIndexManager().searchFiles("vertrag", 10);
        assertEquals(2, results.size());

        results = getIndexManager().searchFiles("rechnung", 10);
        assertEquals(1, results.size());
    }

    /**
     * PFS-5882: a search carries a name: value only when one was typed, and every search asks for one -
     * so the filter has to answer the absence. Read directly instead of through the tokenizer, a missing
     * value threw a NullPointerException out of EVERY Lucene query on the server: 1152 folders answered
     * one search with "Lucene search failed", each of them with an empty list, and a search that finds
     * nothing looks exactly like an empty index.
     */
    @Test
    public void testSearchWithoutNameFilterDoesNotFail() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Report_2024.pdf");
        scanFolder(folder);

        indexAndWait();

        FileInfoCriteria criteria = new FileInfoCriteria();
        criteria.addKeyWord("report");
        criteria.setMaxResults(10);
        assertNull(criteria.getFileName(), "Sanity: no name: filter in this query");

        List<FileInfo> results = getIndexManager().searchFiles(criteria);
        assertEquals(1, results.size(), "A search without a name: filter must answer, not fail");
    }

    /**
     * PFS-5863: a word inside a word is a wildcard query, and a wildcard walks the term dictionary of
     * every index it is asked of - so it waits for a folder that found nothing without it. A folder that
     * answers the plain word keeps its answer to that word.
     */
    @Test
    public void testInsideAWordIsFoundOnlyWhereThePlainWordIsNot() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Bericht 2026.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Jahresbericht 2025.pdf");
        scanFolder(folder);

        indexAndWait();

        List<FileInfo> plain = getIndexManager().searchFiles("bericht", 10);
        assertEquals(1, plain.size(), "The word itself is answered, the round with the wildcard does not run");
        assertEquals("Bericht 2026.pdf", plain.get(0).getFilenameOnly());

        List<FileInfo> starred = getIndexManager().searchFiles("*bericht*", 10);
        assertEquals(2, starred.size(), "A star the user typed asks for both, in the first round");
    }

    /**
     * PFS-5882: the shapes a user can write a pattern in - the sanitizer used to drop the star before
     * anybody could see it, so none of these ever worked.
     */
    @Test
    public void testTypedWildcardShapes() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Jahresbericht 2026.pdf");
        scanFolder(folder);

        indexAndWait();

        assertEquals(1, getIndexManager().searchFiles("*bericht*", 10).size(), "inside a word");
        assertEquals(1, getIndexManager().searchFiles("jahres*", 10).size(), "as a beginning");
        assertEquals(1, getIndexManager().searchFiles("*bericht", 10).size(), "as an ending");
        assertEquals(1, getIndexManager().searchFiles("jahresberi?ht", 10).size(), "one character free");
        assertEquals(0, getIndexManager().searchFiles("*monatsbericht*", 10).size(), "a pattern that fits nothing");
    }

    /** PFS-5882: a pattern in quotes carries its spaces, so it is asked of the whole relative name. */
    @Test
    public void testQuotedWildcardPatternWithSpaces() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Jahres Bericht 2026.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Monats Bericht 2026.pdf");
        scanFolder(folder);

        indexAndWait();

        List<FileInfo> results = getIndexManager().searchFiles("\"*jahres bericht*\"", 10);
        assertEquals(1, results.size());
        assertEquals("Jahres Bericht 2026.pdf", results.get(0).getFilenameOnly());
    }

    /** PFS-5882: the name: filter takes a pattern as well, and it stays a filter on the NAME. */
    @Test
    public void testNameFilterWithAndWithoutPattern() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Jahresbericht 2026.pdf");
        scanFolder(folder);

        indexAndWait();

        FileInfoCriteria pattern = new FileInfoCriteria();
        pattern.setFileName("*bericht*");
        pattern.setMaxResults(10);
        assertEquals(1, getIndexManager().searchFiles(pattern).size(), "name: with a pattern");

        FileInfoCriteria word = new FileInfoCriteria();
        word.setFileName("jahresbericht");
        word.setMaxResults(10);
        assertEquals(1, getIndexManager().searchFiles(word).size(), "name: with a plain word");

        FileInfoCriteria other = new FileInfoCriteria();
        other.setFileName("*monatsbericht*");
        other.setMaxResults(10);
        assertEquals(0, getIndexManager().searchFiles(other).size(), "name: with a pattern that fits nothing");
    }

    @Test
    public void testSearchNoResults() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "document.pdf");
        scanFolder(folder);

        indexAndWait();

        List<FileInfo> results = getIndexManager().searchFiles("nonexistent", 10);
        assertEquals(0, results.size());
    }

    // -----------------------------------------------------------------------
    // Purge files
    // -----------------------------------------------------------------------

    @Test
    public void testPurgeRemovesFromIndex() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "ToPurge.txt");
        scanFolder(folder);

        indexAndWait();
        assertEquals(1, getIndexManager().searchFiles("topurge", 10).size());

        getIndexManager().purgeFiles(folder.getKnownFiles());

        assertEquals(0, getIndexManager().searchFiles("topurge", 10).size());
        assertEquals(0, getIndexManager().getIndexEntryCount());
    }

    // -----------------------------------------------------------------------
    // Subdirectory search
    // -----------------------------------------------------------------------

    @Test
    public void testSearchInSubdirectory() throws Exception {
        Folder folder = getFolder();
        Path subDir = folder.getLocalBase().resolve("invoices");
        TestHelper.createRandomFile(subDir, "Invoice_001.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Invoice_002.pdf");
        scanFolder(folder);

        indexAndWait();

        List<FileInfo> all = getIndexManager().searchFiles("invoice", 10);
        assertTrue(all.size() >= 2, "Should find at least both invoice files");
    }

    // -----------------------------------------------------------------------
    // Rebuild
    // -----------------------------------------------------------------------

    @Test
    public void testRebuildIndex() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "BeforeRebuild.txt");
        scanFolder(folder);

        indexAndWait();

        assertEquals(1, getIndexManager().searchFiles("beforerebuild", 10).size());

        getIndexManager().rebuildIndex();
        TestHelper.waitForCondition(10, () -> !getIndexManager().isRebuilding());
        TestHelper.waitMilliSeconds(500);

        assertEquals(1, getIndexManager().searchFiles("beforerebuild", 10).size());
    }

    // -----------------------------------------------------------------------
    // Index entry count
    // -----------------------------------------------------------------------

    @Test
    public void testIndexEntryCount() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "File1.txt");
        TestHelper.createRandomFile(folder.getLocalBase(), "File2.txt");
        TestHelper.createRandomFile(folder.getLocalBase(), "File3.txt");
        scanFolder(folder);

        indexAndWait();

        assertEquals(3, getIndexManager().getIndexEntryCount());
    }

    // -----------------------------------------------------------------------
    // Empty query
    // -----------------------------------------------------------------------

    @Test
    public void testEmptyQueryReturnsAllFiles() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "AnyFile.txt");
        scanFolder(folder);

        indexAndWait();

        assertTrue(getIndexManager().searchFiles("", 10).size() >= 1,
                "Empty query should return all indexed files");
    }

    // -----------------------------------------------------------------------
    // Umlaut / accent handling
    // -----------------------------------------------------------------------

    @Test
    public void testAccentFolding() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Uebergabe_Protokoll.pdf");
        scanFolder(folder);

        indexAndWait();

        assertTrue(getIndexManager().searchFiles("ueberg", 10).size() > 0,
                "Search for 'ueberg' should find umlauted file");
    }

    /**
     * PFC-3635: names with umlauts and Polish letters are found as typed, accent-folded, in a hyphenated
     * word and through the name: filter - the search cuts them into the same terms the index holds.
     */
    @Test
    public void testUmlautsAndPolishLettersAreFound() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Rechnung-März ąęśżł ÜÖß.txt");
        Path subDir = folder.getLocalBase().resolve("Ordner-ąęż üöß");
        Files.createDirectories(subDir);
        TestHelper.createRandomFile(subDir, "Zażółć gęślą jaźń.txt");
        scanFolder(folder);
        indexAndWait();

        assertOnlyHit("Rechnung-März ąęśżł ÜÖß.txt", "März");
        assertOnlyHit("Rechnung-März ąęśżł ÜÖß.txt", "märz");
        assertOnlyHit("Rechnung-März ąęśżł ÜÖß.txt", "marz");
        assertOnlyHit("Rechnung-März ąęśżł ÜÖß.txt", "Rechnung-März");
        assertOnlyHit("Zażółć gęślą jaźń.txt", "gęślą");
        assertOnlyHit("Zażółć gęślą jaźń.txt", "Zażółć");
        assertOnlyHit("Zażółć gęślą jaźń.txt", "Ordner-ąęż");

        List<FileInfo> byName = searchByFileName("März");
        assertEquals(1, byName.size());
        assertEquals("Rechnung-März ąęśżł ÜÖß.txt", byName.get(0).getFilenameOnly());
    }

    private void assertOnlyHit(String expectedFileName, String query) {
        List<FileInfo> results = getIndexManager().searchFiles(query, 10);
        results.removeIf(FileInfo::isDiretory);
        assertEquals(1, results.size(), "hits for '" + query + "': " + results);
        assertEquals(expectedFileName, results.get(0).getFilenameOnly(), "hit for '" + query + "'");
    }

    // -----------------------------------------------------------------------
    // Multiple index + search cycles
    // -----------------------------------------------------------------------

    @Test
    public void testSearchByModifiedDateRange() throws Exception {
        Folder folder = getFolder();
        Path oldFile = TestHelper.createRandomFile(folder.getLocalBase(), "OldDoc.pdf");
        Path newFile = TestHelper.createRandomFile(folder.getLocalBase(), "NewDoc.pdf");

        long cutoff = 1_500_000_000_000L;
        Files.setLastModifiedTime(oldFile, FileTime.fromMillis(1_400_000_000_000L));
        Files.setLastModifiedTime(newFile, FileTime.fromMillis(1_600_000_000_000L));

        scanFolder(folder);
        indexAndWait();

        FileInfoCriteria after = dateRangeCriteria();
        after.setModifiedAfter(new Date(cutoff));
        List<FileInfo> afterResults = getIndexManager().searchFiles(after);
        assertEquals(1, afterResults.size());
        assertEquals("NewDoc.pdf", afterResults.get(0).getFilenameOnly());

        FileInfoCriteria before = dateRangeCriteria();
        before.setModifiedBefore(new Date(cutoff));
        List<FileInfo> beforeResults = getIndexManager().searchFiles(before);
        assertEquals(1, beforeResults.size());
        assertEquals("OldDoc.pdf", beforeResults.get(0).getFilenameOnly());

        FileInfoCriteria between = dateRangeCriteria();
        between.setModifiedAfter(new Date(1_350_000_000_000L));
        between.setModifiedBefore(new Date(1_450_000_000_000L));
        List<FileInfo> betweenResults = getIndexManager().searchFiles(between);
        assertEquals(1, betweenResults.size());
        assertEquals("OldDoc.pdf", betweenResults.get(0).getFilenameOnly());
    }

    @Test
    public void testSearchByModifiedDateInclusiveBoundary() throws Exception {
        Folder folder = getFolder();
        Path file = TestHelper.createRandomFile(folder.getLocalBase(), "Boundary.pdf");

        long exact = 1_500_000_000_000L;
        Files.setLastModifiedTime(file, FileTime.fromMillis(exact));

        scanFolder(folder);
        indexAndWait();

        FileInfoCriteria atLower = dateRangeCriteria();
        atLower.setModifiedAfter(new Date(exact));
        assertEquals(1, getIndexManager().searchFiles(atLower).size());

        FileInfoCriteria atUpper = dateRangeCriteria();
        atUpper.setModifiedBefore(new Date(exact));
        assertEquals(1, getIndexManager().searchFiles(atUpper).size());

        FileInfoCriteria justAfter = dateRangeCriteria();
        justAfter.setModifiedAfter(new Date(exact + 1));
        assertEquals(0, getIndexManager().searchFiles(justAfter).size());

        FileInfoCriteria justBefore = dateRangeCriteria();
        justBefore.setModifiedBefore(new Date(exact - 1));
        assertEquals(0, getIndexManager().searchFiles(justBefore).size());
    }

    @Test
    public void testSearchByModifiedDateCombinedWithKeyword() throws Exception {
        Folder folder = getFolder();
        Path oldReport = TestHelper.createRandomFile(folder.getLocalBase(), "Report_Old.pdf");
        Path newReport = TestHelper.createRandomFile(folder.getLocalBase(), "Report_New.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Invoice_New.pdf");

        long cutoff = 1_500_000_000_000L;
        Files.setLastModifiedTime(oldReport, FileTime.fromMillis(1_400_000_000_000L));
        Files.setLastModifiedTime(newReport, FileTime.fromMillis(1_600_000_000_000L));

        scanFolder(folder);
        indexAndWait();

        FileInfoCriteria criteria = dateRangeCriteria();
        criteria.addKeyWord("report");
        criteria.setModifiedAfter(new Date(cutoff));

        List<FileInfo> results = getIndexManager().searchFiles(criteria);
        assertEquals(1, results.size());
        assertEquals("Report_New.pdf", results.get(0).getFilenameOnly());
    }

    @Test
    public void testSearchBySizeRange() throws Exception {
        Folder folder = getFolder();
        Path small = folder.getLocalBase().resolve("small.bin");
        Path big = folder.getLocalBase().resolve("big.bin");
        Files.write(small, new byte[100]);
        Files.write(big, new byte[50_000]);

        scanFolder(folder);
        indexAndWait();

        FileInfoCriteria minCrit = dateRangeCriteria();
        minCrit.setMinSize(1_000L);
        List<FileInfo> large = getIndexManager().searchFiles(minCrit);
        assertEquals(1, large.size());
        assertEquals("big.bin", large.get(0).getFilenameOnly());

        FileInfoCriteria maxCrit = dateRangeCriteria();
        maxCrit.setMaxSize(1_000L);
        List<FileInfo> smallRes = getIndexManager().searchFiles(maxCrit);
        assertEquals(1, smallRes.size());
        assertEquals("small.bin", smallRes.get(0).getFilenameOnly());

        FileInfoCriteria between = dateRangeCriteria();
        between.setMinSize(50L);
        between.setMaxSize(200L);
        List<FileInfo> betweenRes = getIndexManager().searchFiles(between);
        assertEquals(1, betweenRes.size());
        assertEquals("small.bin", betweenRes.get(0).getFilenameOnly());

        FileInfoCriteria none = dateRangeCriteria();
        none.setMinSize(1_000_000L);
        assertEquals(0, getIndexManager().searchFiles(none).size());
    }

    @Test
    public void testSearchByCategory() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "holiday.jpg");
        TestHelper.createRandomFile(folder.getLocalBase(), "clip.mp4");
        TestHelper.createRandomFile(folder.getLocalBase(), "report.pdf");
        scanFolder(folder);
        indexAndWait();

        FileInfoCriteria img = dateRangeCriteria();
        img.addCategory("image");
        List<FileInfo> images = getIndexManager().searchFiles(img);
        assertEquals(1, images.size());
        assertEquals("holiday.jpg", images.get(0).getFilenameOnly());

        FileInfoCriteria vid = dateRangeCriteria();
        vid.addCategory("video");
        assertEquals(1, getIndexManager().searchFiles(vid).size());

        FileInfoCriteria pdf = dateRangeCriteria();
        pdf.addCategory("pdf");
        assertEquals(1, getIndexManager().searchFiles(pdf).size(), "a pdf has its own category");

        FileInfoCriteria doc = dateRangeCriteria();
        doc.addCategory("document");
        assertEquals(0, getIndexManager().searchFiles(doc).size(), "and is therefore no document");

        /* Several categories are OR-combined - the image and the pdf, not the video. */
        FileInfoCriteria imageOrPdf = dateRangeCriteria();
        imageOrPdf.addCategory("image");
        imageOrPdf.addCategory("pdf");
        assertEquals(2, getIndexManager().searchFiles(imageOrPdf).size());

        FileInfoCriteria audio = dateRangeCriteria();
        audio.addCategory("audio");
        assertEquals(0, getIndexManager().searchFiles(audio).size());
    }

    @Test
    public void testSortBySizeDescendingAndNameAscending() throws Exception {
        Folder folder = getFolder();
        Files.write(folder.getLocalBase().resolve("banana.bin"), new byte[300]);
        Files.write(folder.getLocalBase().resolve("apple.bin"), new byte[100]);
        Files.write(folder.getLocalBase().resolve("cherry.bin"), new byte[200]);
        scanFolder(folder);
        indexAndWait();

        FileInfoCriteria sizeDesc = dateRangeCriteria();
        sizeDesc.setSortField(FileInfoCriteria.SortField.SIZE);
        sizeDesc.setSortDescending(true);
        List<FileInfo> bySize = getIndexManager().searchFiles(sizeDesc);
        assertEquals(3, bySize.size());
        assertEquals("banana.bin", bySize.get(0).getFilenameOnly());
        assertEquals("cherry.bin", bySize.get(1).getFilenameOnly());
        assertEquals("apple.bin", bySize.get(2).getFilenameOnly());

        FileInfoCriteria nameAsc = dateRangeCriteria();
        nameAsc.setSortField(FileInfoCriteria.SortField.NAME);
        List<FileInfo> byName = getIndexManager().searchFiles(nameAsc);
        assertEquals(3, byName.size());
        assertEquals("apple.bin", byName.get(0).getFilenameOnly());
        assertEquals("banana.bin", byName.get(1).getFilenameOnly());
        assertEquals("cherry.bin", byName.get(2).getFilenameOnly());
    }

    @Test
    public void testSortByDateDescending() throws Exception {
        Folder folder = getFolder();
        Path older = folder.getLocalBase().resolve("older.bin");
        Path newer = folder.getLocalBase().resolve("newer.bin");
        Files.write(older, new byte[10]);
        Files.write(newer, new byte[10]);
        Files.setLastModifiedTime(older, FileTime.fromMillis(1_400_000_000_000L));
        Files.setLastModifiedTime(newer, FileTime.fromMillis(1_600_000_000_000L));
        scanFolder(folder);
        indexAndWait();

        FileInfoCriteria dateDesc = dateRangeCriteria();
        dateDesc.setSortField(FileInfoCriteria.SortField.DATE);
        dateDesc.setSortDescending(true);
        List<FileInfo> byDate = getIndexManager().searchFiles(dateDesc);
        assertEquals(2, byDate.size());
        assertEquals("newer.bin", byDate.get(0).getFilenameOnly());
        assertEquals("older.bin", byDate.get(1).getFilenameOnly());
    }

    @Test
    public void testSuggestTermsByExtensionRankedAndPrefixed() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "a.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "b.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "c.docx");
        scanFolder(folder);
        indexAndWait();

        Map<String, Integer> pdf = getIndexManager().suggestTerms("extensionExact", "pd");
        assertEquals(Integer.valueOf(2), pdf.get("pdf"));
        assertFalse(pdf.containsKey("docx"));

        Map<String, Integer> all = getIndexManager().suggestTerms("extensionExact", "");
        assertTrue(all.containsKey("pdf"));
        assertTrue(all.containsKey("docx"));

        assertTrue(getIndexManager().suggestTerms("extensionExact", "zzz").isEmpty());
    }

    private FileInfoCriteria dateRangeCriteria() {
        FileInfoCriteria criteria = new FileInfoCriteria();
        criteria.addMySelf(getFolder());
        criteria.setRecursive(true);
        criteria.setType(FileInfoCriteria.Type.FILES_AND_DIRECTORIES);
        criteria.setIncludeDeleted(false);
        return criteria;
    }

    @Test
    public void testPhraseSearchRespectsWordOrder() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Annual Financial Report Draft.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Financial Report Annual Draft.pdf");
        scanFolder(folder);
        indexAndWait();

        List<FileInfo> exact = getIndexManager().searchFiles("\"annual financial report\"", 10);
        assertEquals(1, exact.size());
        assertEquals("Annual Financial Report Draft.pdf", exact.get(0).getFilenameOnly());

        List<FileInfo> loose = getIndexManager().searchFiles("annual financial report", 10);
        assertEquals(2, loose.size());

        assertEquals(0, getIndexManager().searchFiles("\"report financial\"", 10).size());
    }

    /**
     * PFS-5653: a suggest field holds the whole value as one term, so a value containing a space survives as
     * one suggestion. Suggesting from an analyzed field would offer its single words instead - which is why
     * every remote operator points at a {@code *Exact} field (see SearchOperatorTest in PF-PRO).
     */
    @Test
    public void testSuggestTermsKeepMultiWordValuesInOneTerm() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "minutes.pdf");
        scanFolder(folder);
        FileInfo file = getFolder().getKnownFiles().iterator().next();
        getFolder().updateTags(file, "[\"Project North\"]");
        indexAndWait();

        Map<String, Integer> exact = getIndexManager().suggestTerms("tagsExact", "pro");
        assertEquals(1, exact.size(), "the whole tag is one suggestion");
        assertTrue(exact.containsKey("project north"), "lowercased, so the prefix scan is case-insensitive");

        Map<String, Integer> analyzed = getIndexManager().suggestTerms("tags", "pro");
        assertTrue(analyzed.containsKey("project"), "the analyzed field only ever holds single words");
        assertFalse(analyzed.containsKey("project north"));
    }

    /**
     * PFS-5653: name: looks at the file name only, while a plain keyword also matches the path a file sits
     * in - that is the whole reason for the operator to exist.
     */
    @Test
    public void testNameFilterIgnoresThePath() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase().resolve("budget"), "notes.txt");
        TestHelper.createRandomFile(folder.getLocalBase(), "budget final.txt");
        scanFolder(folder);
        indexAndWait();

        FileInfoCriteria byKeyword = filesOnlyCriteria();
        byKeyword.addKeyWord("budget");
        assertEquals(2, getIndexManager().searchFiles(byKeyword).size(),
                "the keyword also matches the file inside the budget directory");

        List<FileInfo> named = searchByFileName("budget");
        assertEquals(1, named.size());
        assertEquals("budget final.txt", named.get(0).getFilenameOnly());
    }

    @Test
    public void testNameFilterMatchesEveryWordAnywhereInTheName() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Annual Report 2024.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Report Draft.pdf");
        scanFolder(folder);
        indexAndWait();

        assertEquals(1, searchByFileName("annual report").size());
        assertEquals(2, searchByFileName("report").size());
        assertEquals(2, searchByFileName("repo").size(), "a partial word still matches");
        assertEquals(0, searchByFileName("invoice").size());
    }

    /** PFS-5653: punctuation in a name is dropped when indexing, so the value has to be cut the same way. */
    @Test
    public void testNameFilterSurvivesPunctuation() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "!urgent! memo.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "draft.txt");
        scanFolder(folder);
        indexAndWait();

        assertEquals(1, searchByFileName("!urgent!").size());
        assertEquals(1, searchByFileName("urgent").size(), "the same name without the punctuation");
        assertEquals(2, searchByFileName("!!!").size(), "a value of nothing but punctuation filters nothing");
    }

    /**
     * PFS-5653: a keyword asks about the file, not about who wrote it. The accounts of a server usually
     * share a mail domain, so a keyword matching the editor used to answer with everything those accounts
     * had ever touched - the editor is asked for with "modifiedby:" and "device:".
     */
    @Test
    public void testKeywordDoesNotMatchTheEditor() throws Exception {
        Folder folder = getFolder();
        getController().getMySelf().setNick("Jane Laptop");
        TestHelper.createRandomFile(folder.getLocalBase(), "ledger.pdf");
        scanFolder(folder);
        indexAndWait();

        assertEquals(1, searchByFileName("ledger").size(), "the file is there");
        assertEquals(0, getIndexManager().searchFiles("laptop", 10).size(), "but not under the name of the device that wrote it");

        FileInfoCriteria byDevice = filesOnlyCriteria();
        byDevice.setModifiedByDeviceName("laptop");
        assertEquals(1, getIndexManager().searchFiles(byDevice).size(), "which is what device: is for");
    }

    /**
     * PFS-5653: the editor filters are matched word by word. A device or display name of two words is
     * stored as two terms, so looking for the whole string at once found nothing.
     */
    @Test
    public void testEditorFilterMatchesEveryWordOfTheName() throws Exception {
        Folder folder = getFolder();
        getController().getMySelf().setNick("Jane Laptop");
        TestHelper.createRandomFile(folder.getLocalBase(), "ledger.pdf");
        scanFolder(folder);
        indexAndWait();

        assertEquals(1, searchByDeviceName("Jane Laptop").size());
        assertEquals(1, searchByDeviceName("laptop jane").size(), "the order they were typed in does not matter");
        assertEquals(1, searchByDeviceName("jane").size(), "a single word of the name is enough");
        assertEquals(0, searchByDeviceName("jane desktop").size(), "one word of two that does not fit rules the file out");

        FileInfoCriteria byEditor = filesOnlyCriteria();
        byEditor.setModifiedBy("Jane Laptop");
        assertEquals(1, getIndexManager().searchFiles(byEditor).size(), "modifiedby: reaches the device nick as well");
    }

    private List<FileInfo> searchByDeviceName(String deviceName) {
        FileInfoCriteria criteria = filesOnlyCriteria();
        criteria.setModifiedByDeviceName(deviceName);
        return getIndexManager().searchFiles(criteria);
    }

    private List<FileInfo> searchByFileName(String fileName) {
        FileInfoCriteria criteria = filesOnlyCriteria();
        criteria.setFileName(fileName);
        return getIndexManager().searchFiles(criteria);
    }

    /** Directories carry a file name too - excluding them keeps the name: assertions about files. */
    private FileInfoCriteria filesOnlyCriteria() {
        FileInfoCriteria criteria = new FileInfoCriteria();
        criteria.addMySelf(getFolder());
        criteria.setRecursive(true);
        criteria.setType(FileInfoCriteria.Type.FILES_ONLY);
        return criteria;
    }

    /** PFS-5653: typo tolerance is a fallback - a query that found something is not re-run fuzzily. */
    @Test
    public void testFuzzyOnlyKicksInWhenNothingWasFound() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Mueller Vertrag.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Mueler Notiz.pdf");
        scanFolder(folder);
        indexAndWait();

        List<FileInfo> exact = getIndexManager().searchFiles("mueller", 10);
        assertEquals(1, exact.size(), "the near-miss must not dilute a query that matches exactly");
        assertEquals("Mueller Vertrag.pdf", exact.get(0).getFilenameOnly());

        /* "muellre" matches nothing exactly, so the fallback runs and both near-misses come back - which is
         * precisely the widening that must not happen while "mueller" still has an exact hit. */
        assertEquals(2, getIndexManager().searchFiles("muellre", 10).size(),
                "a typo that matches nothing exactly falls back to fuzzy");
    }

    @Test
    public void testFuzzyCanBeSwitchedOff() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Mueller Vertrag.pdf");
        scanFolder(folder);
        indexAndWait();

        assertEquals(1, getIndexManager().searchFiles("muellre", 10).size());

        ConfigurationEntry.SEARCH_INDEX_FUZZY_ENABLED.setValue(getController(), false);
        assertEquals(0, getIndexManager().searchFiles("muellre", 10).size(), "no typo tolerance once disabled");
        assertEquals(1, getIndexManager().searchFiles("mueller", 10).size(), "exact matching still works");
    }

    /** PFS-5653: a quoted single word asks for the exact term, not for a prefix/wildcard/fuzzy match. */
    @Test
    public void testQuotedSingleWordIsMatchedExactly() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Mueller Vertrag.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Muellerhaus Notiz.pdf");
        scanFolder(folder);
        indexAndWait();

        List<FileInfo> quoted = getIndexManager().searchFiles("\"mueller\"", 10);
        assertEquals(1, quoted.size());
        assertEquals("Mueller Vertrag.pdf", quoted.get(0).getFilenameOnly());

        assertEquals(2, getIndexManager().searchFiles("mueller", 10).size(),
                "unquoted still matches the longer name too");
    }

    @Test
    public void testFuzzyTypoTolerance() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Mueller Vertrag.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Report Summary.pdf");
        scanFolder(folder);
        indexAndWait();

        assertTrue(getIndexManager().searchFiles("mueler", 10).size() >= 1,
                "typo 'mueler' should still find Mueller");
        assertTrue(getIndexManager().searchFiles("reprot", 10).size() >= 1,
                "typo 'reprot' should still find Report");
        assertEquals(0, getIndexManager().searchFiles("xyzqwk", 10).size(),
                "nonsense must not match");
    }

    @Test
    public void testNegationExcludesTerm() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Report_Annual.pdf");
        TestHelper.createRandomFile(folder.getLocalBase(), "Report_Monthly.pdf");
        scanFolder(folder);
        indexAndWait();

        assertEquals(2, getIndexManager().searchFiles("report", 10).size());

        List<FileInfo> excluded = getIndexManager().searchFiles("report -annual", 10);
        assertEquals(1, excluded.size());
        assertEquals("Report_Monthly.pdf", excluded.get(0).getFilenameOnly());
    }

    @Test
    public void testNegationOnlyReturnsEverythingElse() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "KeepMe.txt");
        TestHelper.createRandomFile(folder.getLocalBase(), "DropVideo.txt");
        scanFolder(folder);
        indexAndWait();

        List<FileInfo> results = getIndexManager().searchFiles("-dropvideo", 10);
        assertEquals(1, results.size());
        assertEquals("KeepMe.txt", results.get(0).getFilenameOnly());
    }

    // -----------------------------------------------------------------------
    // PFC-3635: a hyphenated search word is cut like the index cut the name
    // -----------------------------------------------------------------------

    @Test
    public void testHyphenatedWordFindsTheHyphenatedName() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Test-Faktura-2026.txt");
        TestHelper.createRandomFile(folder.getLocalBase(), "Faktura 2025.txt");
        scanFolder(folder);
        indexAndWait();

        List<FileInfo> full = getIndexManager().searchFiles("Test-Faktura-2026", 10);
        assertEquals(1, full.size());
        assertEquals("Test-Faktura-2026.txt", full.get(0).getFilenameOnly());
        List<FileInfo> part = getIndexManager().searchFiles("faktura-2026", 10);
        assertEquals(1, part.size());
        assertEquals("Test-Faktura-2026.txt", part.get(0).getFilenameOnly());
        assertEquals(2, getIndexManager().searchFiles("faktura", 10).size(), "the words on their own still reach both");
    }

    @Test
    public void testNegatedHyphenatedWordExcludesTheName() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Test-Faktura-2026.txt");
        TestHelper.createRandomFile(folder.getLocalBase(), "Faktura 2025.txt");
        scanFolder(folder);
        indexAndWait();

        List<FileInfo> results = getIndexManager().searchFiles("faktura -faktura-2026", 10);
        assertEquals(1, results.size());
        assertEquals("Faktura 2025.txt", results.get(0).getFilenameOnly());
    }

    @Test
    public void testQuotedHyphenatedWordIsAPhrase() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Test-Faktura-2026.txt");
        TestHelper.createRandomFile(folder.getLocalBase(), "Faktura-Test 2026.txt");
        scanFolder(folder);
        indexAndWait();

        assertEquals(2, getIndexManager().searchFiles("faktura 2026", 10).size(), "both carry the words");
        List<FileInfo> phrase = getIndexManager().searchFiles("\"faktura-2026\"", 10);
        assertEquals(1, phrase.size(), "only one has them side by side");
        assertEquals("Test-Faktura-2026.txt", phrase.get(0).getFilenameOnly());
    }

    @Test
    public void testNameFilterWithHyphenatedWord() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "Test-Faktura-2026.txt");
        TestHelper.createRandomFile(folder.getLocalBase(), "Faktura 2025.txt");
        scanFolder(folder);
        indexAndWait();

        List<FileInfo> results = searchByFileName("faktura-2026");
        assertEquals(1, results.size());
        assertEquals("Test-Faktura-2026.txt", results.get(0).getFilenameOnly());
    }

    @Test
    public void testIncrementalIndexing() throws Exception {
        Folder folder = getFolder();
        TestHelper.createRandomFile(folder.getLocalBase(), "First.txt");
        scanFolder(folder);
        indexAndWait();
        assertEquals(1, getIndexManager().getIndexEntryCount());

        TestHelper.createRandomFile(folder.getLocalBase(), "Second.txt");
        scanFolder(folder);
        indexAndWait();
        assertEquals(2, getIndexManager().getIndexEntryCount());

        assertEquals(1, getIndexManager().searchFiles("first", 10).size());
        assertEquals(1, getIndexManager().searchFiles("second", 10).size());
    }
}