/*
 * Copyright 2024 - 2027 dal33t GmbH. All rights reserved.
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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.logging.Filter;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import org.junit.jupiter.api.Test;

/** PFS-3277: a database conflict is retried by its caller and raises no alarm, a lost database still does. */
public class LoggingManagerFilterTest {

    private static final String HIBERNATE_5 = "org.hibernate.engine.jdbc.spi.SqlExceptionHelper";
    private static final String HIBERNATE_3 = "org.hibernate.util.JDBCExceptionReporter";

    private final Filter filter = LoggingManager.getCountingHandler().getFilter();

    private boolean isLoggable(String logger, Level level, String message) {
        LogRecord record = new LogRecord(level, message);
        record.setLoggerName(logger);
        return filter.isLoggable(record);
    }

    @Test
    public void testDatabaseConflictIsNotLogged() {
        for (String logger : new String[]{HIBERNATE_5, HIBERNATE_3}) {
            assertFalse(isLoggable(logger, Level.WARNING, "SQL Error: 1213, SQLState: 40001"));
            assertFalse(isLoggable(logger, Level.WARNING, "SQL Error: 1020, SQLState: HY000"));
            assertFalse(isLoggable(logger, Level.SEVERE,
                "(conn=9) Deadlock found when trying to get lock; try restarting transaction"));
            assertFalse(isLoggable(logger, Level.SEVERE,
                "(conn=13) Record has changed since last read in table 'FolderSettings'"));
            assertFalse(isLoggable(logger, Level.SEVERE,
                "Got error 149 - 'Lock deadlock; Retry transaction' during COMMIT"));
        }
    }

    @Test
    public void testDatabaseProblemIsLogged() {
        assertTrue(isLoggable(HIBERNATE_5, Level.SEVERE, "(conn=115805) Socket error"));
        assertTrue(isLoggable(HIBERNATE_5, Level.SEVERE,
            "Connections could not be acquired from the underlying database!"));
        assertTrue(isLoggable(HIBERNATE_5, Level.SEVERE,
            "(conn=225) Cannot add or update a child row: a foreign key constraint fails"));
        assertTrue(isLoggable("de.dal33t.powerfolder.Test", Level.SEVERE, "Deadlock found"));
    }
}
