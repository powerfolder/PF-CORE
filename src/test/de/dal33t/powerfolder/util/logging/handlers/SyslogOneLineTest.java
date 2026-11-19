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
package de.dal33t.powerfolder.util.logging.handlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;

/**
 * A syslog receiver splits at every line break: each record has to reach it as one line.
 */
public class SyslogOneLineTest {

    private final AbstractSyslogHandler handler = new AbstractSyslogHandler() {
        @Override
        protected boolean isConnected() {
            return true;
        }

        @Override
        public void connect() {
        }

        @Override
        protected void send(byte[] data) {
        }
    };

    @Test
    public void multiLineMessageIsJoined() {
        LogRecord record = new LogRecord(Level.INFO, "Save successful:\nAccount: a\r\nLocal file: b\n");
        record.setLoggerName("de.dal33t.Test");
        assertEquals("[Test] Save successful: | Account: a | Local file: b", handler.formatMessage(record));
    }

    @Test
    public void stackTraceIsJoined() {
        LogRecord record = new LogRecord(Level.WARNING, "file: failed");
        record.setThrown(new IllegalStateException("broken"));
        String message = handler.formatMessage(record);
        assertFalse(message.contains("\n") || message.contains("\r") || message.contains("\t"), message);
        assertTrue(message.startsWith("[unknown] file: failed | java.lang.IllegalStateException: broken | at "),
                message);
    }

    @Test
    public void singleLineStaysAsIs() {
        assertEquals("a: b", AbstractSyslogHandler.oneLine("a: b"));
        assertEquals("", AbstractSyslogHandler.oneLine("\0"));
    }
}
