/*
 * Copyright 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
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
package de.dal33t.powerfolder.util.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URL;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import de.dal33t.powerfolder.Controller;

/**
 * INT-2031: Update checks and downloads over https only. Everything here is refused before any connection, so the
 * tests need no network.
 */
public class UpdaterHttpsTest {

    private static final String EXE = "https://download.example.com/win/PowerFolder_Latest_Installer.exe";

    @Test
    public void plainHttpVersionCheckRefused() {
        UpdateSetting settings = settings("http://127.0.0.1:9/PowerFolderPro_LatestVersion.txt", null, EXE);
        assertNull(updater(settings).latestReleaseVersionAvailable());
    }

    @Test
    public void refusedCheckReportedAsFailed() {
        UpdaterHandler handler = mock(UpdaterHandler.class);
        when(handler.shouldCheckForNewVersion()).thenReturn(true);
        UpdateSetting settings = settings("http://127.0.0.1:9/PowerFolderPro_LatestVersion.txt", null, EXE);
        new Updater(mock(Controller.class), settings, handler).run();

        ArgumentCaptor<UpdaterEvent> event = ArgumentCaptor.forClass(UpdaterEvent.class);
        verify(handler).noNewReleaseAvailable(event.capture());
        verify(handler, never()).newReleaseAvailable(event.capture());
        assertTrue(event.getValue().isCheckFailed(), "Not 'no update available'");
    }

    @Test
    public void plainHttpDownloadRefused() throws Exception {
        assertNull(updater(settings(null, null, EXE)).download(new URL("http://127.0.0.1:9/PowerFolder.jar"), null));
    }

    @Test
    public void plainHttpDownloadInfoFallsBackToHttpsExe() throws Exception {
        UpdateSetting settings = settings(null, "http://127.0.0.1:9/PowerFolder_DownloadLocation.txt", EXE);
        assertEquals(new URL(EXE), updater(settings).getReleaseExeURL());
    }

    @Test
    public void plainHttpExeNotOffered() {
        UpdateSetting settings = settings(null, "", "http://127.0.0.1:9/PowerFolder_Latest_Installer.exe");
        assertNull(updater(settings).getReleaseExeURL());
        assertNull(updater(settings(null, null, null)).getReleaseExeURL(), "Nothing configured");
    }

    @Test
    public void firstHttpsLinkOfTheInfoFile() throws Exception {
        assertEquals(new URL("https://a.example.com/Server.tar.gz"),
            Updater.firstHttpsLink("https://a.example.com/Server.tar.gz\r\nhttps://a.example.com/Server.exe\r\n"));
        assertEquals(new URL("https://a.example.com/Client.exe"),
            Updater.firstHttpsLink("  https://a.example.com/Client.exe \n"));
        assertThrows(IOException.class, () -> Updater.firstHttpsLink("http://a.example.com/Client.exe"));
        assertThrows(IOException.class,
            () -> Updater.firstHttpsLink("http://a.example.com/Client.exe\nhttps://a.example.com/Client.exe"));
        assertThrows(IOException.class, () -> Updater.firstHttpsLink(""));
        assertThrows(IOException.class, () -> Updater.firstHttpsLink("<html>Multiple Choices</html>"));
    }

    private static Updater updater(UpdateSetting settings) {
        return new Updater(mock(Controller.class), settings, mock(UpdaterHandler.class));
    }

    private static UpdateSetting settings(String versionCheckURL, String downloadLinkInfoURL, String windowsExeURL) {
        UpdateSetting settings = new UpdateSetting();
        settings.versionCheckURL = versionCheckURL;
        settings.downloadLinkInfoURL = downloadLinkInfoURL;
        settings.windowsExeURL = windowsExeURL;
        return settings;
    }
}
