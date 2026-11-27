package de.dal33t.powerfolder.folder;

import de.dal33t.powerfolder.light.FolderStatisticInfo;
import junit.framework.TestCase;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class FolderStatisticInfoTest extends TestCase {

    // public void testLoadAll() {
    // File baseDir = new File(
    // "C:\\Users\\sprajc.POWERFOLDER\\Desktop\\powerfolder_daily_2013-06-15_04-10");
    // testLoad(baseDir);
    // }

    /**
     * PFS-818: Exceptions while running with dynamic folder mounting / shared
     * storage
     */
    public void testCorruptFiles() {
        //assertNull(testCorruptFile(Paths
        //    .get("src/test-resources/FolderStatisticInfo_OOM.txt")));
        assertNotNull(testCorruptFile(Paths
            .get("src/test-resources/FolderStatisticInfo_NPE.txt")));
        assertNotNull(testCorruptFile(Paths
            .get("src/test-resources/FolderStatisticInfo_OK.txt")));

    }

    private FolderStatisticInfo testCorruptFile(Path file) {
        if (Files.notExists(file)) {
            fail("Testfile not found " + file);
        }
        try {
            return FolderStatisticInfo.load(file);
        } catch (Throwable t) {
            fail("Throwable " + t);
            t.printStackTrace();
        }
        return null;
    }

    /** INT-1979: the statistic lies in the folder - an object other than a statistic planted there is never read. */
    public void testPlantedObjectIsNotDeserialized() throws Exception {
        Path file = Files.createTempFile("FolderStatistic", ".planted");
        try {
            try (ObjectOutputStream out = new ObjectOutputStream(Files.newOutputStream(file))) {
                out.writeObject(new Planted());
            }
            Planted.read = false;
            assertNull(FolderStatisticInfo.load(file));
            assertFalse("Its readObject never ran", Planted.read);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** Stands in for a gadget: its readObject would run on deserialization. */
    private static final class Planted implements Serializable {
        private static final long serialVersionUID = 1L;
        static volatile boolean read;

        private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
            read = true;
            in.defaultReadObject();
        }
    }
}
