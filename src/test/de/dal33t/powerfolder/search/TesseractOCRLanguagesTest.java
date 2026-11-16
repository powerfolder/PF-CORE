package de.dal33t.powerfolder.search;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * PFC-3626: the index metadata compares the configured OCR languages without building the engine, so they resolve
 * from the configuration alone - the same way the engine resolves them.
 */
public class TesseractOCRLanguagesTest {

    @Test
    public void configuredLanguagesResolveWithoutTheEngine() {
        assertEquals("eng+deu", TesseractOCR.resolveLanguageConfig("fast"));
        assertEquals("eng+deu", TesseractOCR.resolveLanguageConfig(" FAST "));
        assertEquals("deu+fra", TesseractOCR.resolveLanguageConfig("de, fr;de"));
        assertEquals("eng+deu+fra", TesseractOCR.resolveLanguageConfig("en+de+fr"));
    }
}
