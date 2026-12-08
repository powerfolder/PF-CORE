package de.dal33t.powerfolder.util.os.Win32;

import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.distribution.Distribution;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Properties;
import java.util.prefs.Preferences;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PFI-86: The installer leaves its autostart choice in the installation folder. The client sets up the startup item of
 * its own user once per installation, only without one yet and only if the user never switched it off.
 */
public class WinUtilsInstallerAutostartTest {

    private static final long INSTALLED = 1_765_000_000_000L;

    @TempDir
    Path dir;
    private Preferences prefs;
    private Controller controller;
    private WinUtils winUtils;

    @BeforeEach
    public void setUp() throws IOException {
        prefs = mock(Preferences.class);
        controller = mock(Controller.class);
        when(controller.getPreferences()).thenReturn(prefs);
        winUtils = mock(WinUtils.class);
        doCallRealMethod().when(winUtils).applyInstallerAutostart(any(), any());
    }

    private Path autostartFile(String content, long installed) throws IOException {
        Path file = dir.resolve(WinUtils.INSTALLER_AUTOSTART_FILE);
        Files.writeString(file, content, StandardCharsets.ISO_8859_1);
        Files.setLastModifiedTime(file, FileTime.fromMillis(installed));
        return file;
    }

    private Path autostartFile(String content) throws IOException {
        return autostartFile(content, INSTALLED);
    }

    @Test
    public void readsTheChoiceAndTheInstallation() throws IOException {
        WinUtils.InstallerAutostart off = WinUtils.readInstallerAutostart(
            autostartFile("# written by the installer\r\nautostart=false\r\n"));
        assertNotNull(off);
        assertFalse(off.enabled());
        assertEquals(INSTALLED, off.installed());

        WinUtils.InstallerAutostart on = WinUtils.readInstallerAutostart(autostartFile("autostart= TRUE \r\n"));
        assertNotNull(on);
        assertTrue(on.enabled());
    }

    @Test
    public void noChoiceWithoutAValidFile() throws IOException {
        assertNull(WinUtils.readInstallerAutostart(null));
        assertNull(WinUtils.readInstallerAutostart(dir.resolve("missing.properties")));
        assertNull(WinUtils.readInstallerAutostart(autostartFile("")));
        assertNull(WinUtils.readInstallerAutostart(autostartFile("autostart=yes")), "neither true nor false");
        assertNull(WinUtils.readInstallerAutostart(autostartFile("autostart=\\uZZZZ")), "broken escape");
    }

    @Test
    public void decision() {
        WinUtils.InstallerAutostart on = new WinUtils.InstallerAutostart(true, INSTALLED);
        WinUtils.InstallerAutostart off = new WinUtils.InstallerAutostart(false, INSTALLED);
        assertTrue(WinUtils.isStartupToSetUp(on, false, prefs));
        assertFalse(WinUtils.isStartupToSetUp(off, false, prefs));
        assertFalse(WinUtils.isStartupToSetUp(on, true, prefs), "an existing startup item stays as it is");
        assertFalse(WinUtils.isStartupToSetUp(null, false, prefs));

        when(prefs.getBoolean(eq(WinUtils.PREF_STARTUP_SWITCHED_OFF), anyBoolean())).thenReturn(true);
        assertFalse(WinUtils.isStartupToSetUp(on, false, prefs), "the user switched it off");

        when(prefs.getBoolean(eq(WinUtils.PREF_STARTUP_SWITCHED_OFF), anyBoolean())).thenReturn(false);
        when(prefs.getLong(eq(WinUtils.PREF_INSTALLER_AUTOSTART_DONE), anyLong())).thenReturn(INSTALLED);
        assertFalse(WinUtils.isStartupToSetUp(on, false, prefs), "once per installation");
    }

    @Test
    public void autostartFalseNeverSetsUpTheStartupItem() throws IOException {
        WinUtils.InstallerAutostart off = WinUtils.readInstallerAutostart(autostartFile("autostart=false"));
        winUtils.applyInstallerAutostart(off, controller);
        verify(winUtils, never()).setPFStartup(anyBoolean(), any());
        verify(prefs).putLong(WinUtils.PREF_INSTALLER_AUTOSTART_DONE, INSTALLED);
    }

    @Test
    public void autostartTrueSetsUpTheStartupItemOfThisUser() throws IOException {
        WinUtils.InstallerAutostart on = WinUtils.readInstallerAutostart(autostartFile("autostart=true"));
        winUtils.applyInstallerAutostart(on, controller);
        verify(winUtils).setPFStartup(true, controller);
        verify(winUtils, never()).setPFStartup(false, controller);
        verify(prefs).putLong(WinUtils.PREF_INSTALLER_AUTOSTART_DONE, INSTALLED);
    }

    @Test
    public void aLinkTheInstallerCreatedStaysAsItIs() throws IOException {
        when(winUtils.hasPFStartup(controller)).thenReturn(true);
        winUtils.applyInstallerAutostart(new WinUtils.InstallerAutostart(true, INSTALLED), controller);
        verify(winUtils, never()).setPFStartup(anyBoolean(), any());
        verify(prefs).putLong(WinUtils.PREF_INSTALLER_AUTOSTART_DONE, INSTALLED);
    }

    @Test
    public void oncePerInstallation() throws IOException {
        when(prefs.getLong(eq(WinUtils.PREF_INSTALLER_AUTOSTART_DONE), anyLong())).thenReturn(INSTALLED);
        winUtils.applyInstallerAutostart(WinUtils.readInstallerAutostart(autostartFile("autostart=true")), controller);
        verify(winUtils, never()).setPFStartup(anyBoolean(), any());

        long update = INSTALLED + 60_000L;
        winUtils.applyInstallerAutostart(
            WinUtils.readInstallerAutostart(autostartFile("autostart=true", update)), controller);
        verify(winUtils).setPFStartup(true, controller);
        verify(prefs).putLong(WinUtils.PREF_INSTALLER_AUTOSTART_DONE, update);
    }

    @Test
    public void failureIsTriedAgainOnTheNextStart() throws IOException {
        doThrow(new UnsupportedOperationException("no exe")).when(winUtils).setPFStartup(true, controller);
        winUtils.applyInstallerAutostart(new WinUtils.InstallerAutostart(true, INSTALLED), controller);
        verify(prefs, never()).putLong(eq(WinUtils.PREF_INSTALLER_AUTOSTART_DONE), anyLong());
    }

    private void startupFolder(Path startup, String binaryName) throws IOException {
        Distribution distribution = mock(Distribution.class);
        when(distribution.getName()).thenReturn("PowerFolder");
        when(distribution.getBinaryName()).thenReturn(dir.resolve(binaryName).toString());
        when(controller.getDistribution()).thenReturn(distribution);
        when(controller.getConfig()).thenReturn(new Properties());
        Files.createDirectories(startup);
        doCallRealMethod().when(winUtils).setPFStartup(anyBoolean(), any());
        doReturn(startup).when(winUtils).getStartupFolder();
    }

    @Test
    public void switchingTheStartupItemOnAndOffRecordsTheChoice() throws IOException {
        Path startup = dir.resolve("Startup");
        startupFolder(startup, "PowerFolder");
        Files.createFile(dir.resolve("PowerFolder.exe"));
        doNothing().when(winUtils).createStartupLink(any(), any());

        winUtils.setPFStartup(true, controller);
        verify(winUtils).createStartupLink(any(), eq(startup.resolve("PowerFolder.lnk")));
        verify(prefs).putBoolean(WinUtils.PREF_STARTUP_SWITCHED_OFF, false);

        Files.createFile(startup.resolve("PowerFolder.lnk"));
        winUtils.setPFStartup(false, controller);
        assertFalse(Files.exists(startup.resolve("PowerFolder.lnk")));
        verify(prefs).putBoolean(WinUtils.PREF_STARTUP_SWITCHED_OFF, true);
    }

    @Test
    public void aFailedLinkOperationRecordsNothing() throws IOException {
        Path startup = dir.resolve("Startup");
        startupFolder(startup, "Missing");
        assertThrows(UnsupportedOperationException.class, () -> winUtils.setPFStartup(false, controller));

        Files.createFile(dir.resolve("Missing.exe"));
        doThrow(new IOException("access denied")).when(winUtils).createStartupLink(any(), any());
        assertThrows(IOException.class, () -> winUtils.setPFStartup(true, controller));
        verify(prefs, never()).putBoolean(eq(WinUtils.PREF_STARTUP_SWITCHED_OFF), anyBoolean());
    }
}
