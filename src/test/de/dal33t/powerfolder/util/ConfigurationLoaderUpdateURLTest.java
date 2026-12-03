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
package de.dal33t.powerfolder.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Properties;

import org.junit.jupiter.api.Test;

import de.dal33t.powerfolder.ConfigurationEntry;

/**
 * INT-2031: The http update URLs older versions stored with their powerfolder.com defaults move to https, exactly
 * these. Any other http URL stays and the update check refuses it.
 */
public class ConfigurationLoaderUpdateURLTest {

    private static final String VERSION = ConfigurationEntry.UPDATE_VERSION_URL.getConfigKey();
    private static final String INFO = ConfigurationEntry.UPDATE_DOWNLOADLINK_INFO_URL.getConfigKey();
    private static final String EXE = ConfigurationEntry.UPDATE_WINDOWS_EXE_URL.getConfigKey();

    @Test
    public void ownOldDefaultsMoveToHttps() {
        Properties config = new Properties();
        config.setProperty(VERSION, "http://checkversion.powerfolder.com/PowerFolderServer_LatestVersion.txt");
        config.setProperty(INFO, "http://checkversion.powerfolder.com/PowerFolderServer_DownloadLocation.txt");
        config.setProperty(EXE, "http://download.powerfolder.com/server/win/PowerFolderServer_Latest_Win_Installer.exe");

        assertEquals(3, ConfigurationLoader.upgradeOwnUpdateURLs(config));
        assertEquals("https://checkversion.powerfolder.com/PowerFolderServer_LatestVersion.txt",
            config.getProperty(VERSION));
        assertEquals("https://checkversion.powerfolder.com/PowerFolderServer_DownloadLocation.txt",
            config.getProperty(INFO));
        assertEquals("https://download.powerfolder.com/server/win/PowerFolderServer_Latest_Win_Installer.exe",
            config.getProperty(EXE));

        assertEquals(0, ConfigurationLoader.upgradeOwnUpdateURLs(config), "Once only");
    }

    @Test
    public void otherHttpURLsStay() {
        Properties config = new Properties();
        config.setProperty(VERSION, "http://mirror.example.com/PowerFolderPro_LatestVersion.txt");
        config.setProperty(INFO, "http://checkversion.powerfolder.com.example.com/PowerFolder_DownloadLocation.txt");
        config.setProperty(EXE, "$server_url/client_deployment/PowerFolder_Latest_Installer.exe");
        config.setProperty("web.download.client.url", "http://download.powerfolder.com/pro/win/a.exe");

        assertEquals(0, ConfigurationLoader.upgradeOwnUpdateURLs(config));
        assertEquals("http://mirror.example.com/PowerFolderPro_LatestVersion.txt", config.getProperty(VERSION));
        assertEquals("http://checkversion.powerfolder.com.example.com/PowerFolder_DownloadLocation.txt",
            config.getProperty(INFO));
        assertEquals("$server_url/client_deployment/PowerFolder_Latest_Installer.exe", config.getProperty(EXE));
        assertEquals("http://download.powerfolder.com/pro/win/a.exe", config.getProperty("web.download.client.url"),
            "Not an update URL");
    }

    @Test
    public void unsetStaysUnset() {
        Properties config = new Properties();
        assertEquals(0, ConfigurationLoader.upgradeOwnUpdateURLs(config));
        assertNull(config.getProperty(VERSION));
    }
}
