/*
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
package de.dal33t.powerfolder.util.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Properties;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.util.logging.handlers.AbstractSyslogHandler;
import de.dal33t.powerfolder.util.logging.handlers.TCPTLSSyslogHandler;
import de.dal33t.powerfolder.util.logging.handlers.UDPSyslogHandler;

/**
 * PFS-4549: a server sends syslog by log.syslog.host and log.syslog.level, verbose or not, a UI client only with
 * verbose. A reconfiguration never leaves a handler (thread, socket) behind.
 */
public class LoggingManagerSyslogTest {

    /** Nothing listens there: the TCP handler connects only on the first message, none is sent at SEVERE */
    private static final int PORT = 47514;

    private final Properties config = new Properties();
    private Controller controller;

    @BeforeEach
    public void setUp() {
        controller = mock(Controller.class);
        when(controller.getConfig()).thenReturn(config);
    }

    @AfterEach
    public void tearDown() {
        LoggingManager.removeSyslogLogging();
    }

    @Test
    public void noHostNoHandler() {
        LoggingManager.configureSyslogLogging(controller, false);

        assertNull(LoggingManager.getSyslogHandler());
    }

    @Test
    public void hostSetForwardsAtDefaultLevel() {
        config.setProperty(ConfigurationEntry.LOG_SYSLOG_HOST.getConfigKey(), "localhost");

        LoggingManager.configureSyslogLogging(controller, false);

        AbstractSyslogHandler handler = LoggingManager.getSyslogHandler();
        assertTrue(handler instanceof UDPSyslogHandler, String.valueOf(handler));
        assertEquals(Level.INFO, handler.getLevel());
        assertTrue(Arrays.asList(rootHandlers()).contains(handler));
    }

    @Test
    public void uiClientSendsOnlyWithVerbose() {
        config.setProperty(ConfigurationEntry.LOG_SYSLOG_HOST.getConfigKey(), "localhost");
        when(controller.isUIEnabled()).thenReturn(true);

        LoggingManager.configureSyslogLogging(controller, false);
        assertNull(LoggingManager.getSyslogHandler());

        LoggingManager.configureSyslogLogging(controller, true);
        assertNotNull(LoggingManager.getSyslogHandler());

        // verbose switched off again
        LoggingManager.configureSyslogLogging(controller, false);
        assertNull(LoggingManager.getSyslogHandler());
    }

    @Test
    public void disabledLevelMeansNoHandler() {
        configureTCP(PORT, "severe");
        LoggingManager.configureSyslogLogging(controller, false);
        AbstractSyslogHandler handler = LoggingManager.getSyslogHandler();
        assertNotNull(handler);

        for (String disabled : new String[]{"disabled", "DISABLED", "off", ""}) {
            config.setProperty(ConfigurationEntry.LOG_LEVEL_SYSLOG.getConfigKey(), disabled);
            LoggingManager.configureSyslogLogging(controller, false);

            assertNull(LoggingManager.getSyslogHandler(), disabled);
        }
        assertFalse(Arrays.asList(rootHandlers()).contains(handler));
        assertEquals(0, drainThreads(PORT));
    }

    @Test
    public void unknownLevelForwardsWarnings() {
        config.setProperty(ConfigurationEntry.LOG_SYSLOG_HOST.getConfigKey(), "localhost");
        config.setProperty(ConfigurationEntry.LOG_LEVEL_SYSLOG.getConfigKey(), "chatty");

        LoggingManager.configureSyslogLogging(controller, false);

        assertEquals(Level.WARNING, LoggingManager.getSyslogHandler().getLevel());
    }

    @Test
    public void unchangedConfigKeepsTheHandler() {
        configureTCP(PORT, "severe");
        LoggingManager.configureSyslogLogging(controller, false);
        AbstractSyslogHandler handler = LoggingManager.getSyslogHandler();
        assertTrue(handler instanceof TCPTLSSyslogHandler, String.valueOf(handler));

        // Midnight: initLogger runs again
        LoggingManager.configureSyslogLogging(controller, false);
        config.setProperty(ConfigurationEntry.LOG_LEVEL_SYSLOG.getConfigKey(), "warning");
        LoggingManager.configureSyslogLogging(controller, false);

        assertSame(handler, LoggingManager.getSyslogHandler());
        assertEquals(Level.WARNING, handler.getLevel());
        assertEquals(1, drainThreads(PORT));
        assertEquals(1, Arrays.stream(rootHandlers()).filter(h -> h instanceof AbstractSyslogHandler).count());
    }

    @Test
    public void changedReceiverClosesTheOldHandler() {
        configureTCP(PORT, "severe");
        LoggingManager.configureSyslogLogging(controller, false);
        AbstractSyslogHandler oldHandler = LoggingManager.getSyslogHandler();

        config.setProperty(ConfigurationEntry.LOG_SYSLOG_PORT.getConfigKey(), String.valueOf(PORT + 1));
        LoggingManager.configureSyslogLogging(controller, false);

        assertNotSame(oldHandler, LoggingManager.getSyslogHandler());
        assertEquals(0, drainThreads(PORT));
        assertEquals(1, drainThreads(PORT + 1));
        assertFalse(Arrays.asList(rootHandlers()).contains(oldHandler));
    }

    private void configureTCP(int port, String level) {
        config.setProperty(ConfigurationEntry.LOG_SYSLOG_HOST.getConfigKey(), "localhost");
        config.setProperty(ConfigurationEntry.LOG_SYSLOG_PORT.getConfigKey(), String.valueOf(port));
        config.setProperty(ConfigurationEntry.LOG_SYSLOG_CONNECTION.getConfigKey(), "TCP");
        config.setProperty(ConfigurationEntry.LOG_LEVEL_SYSLOG.getConfigKey(), level);
    }

    private static long drainThreads(int port) {
        String name = "SyslogDrain-localhost:" + port;
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && name.equals(t.getName()))
            .count();
    }

    private static Handler[] rootHandlers() {
        return Logger.getLogger("").getHandlers();
    }
}
