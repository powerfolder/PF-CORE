/*
 * Copyright 2004 - 2027 dal33t GmbH. All rights reserved.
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
package de.dal33t.powerfolder.util.logging;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.logging.FileHandler;
import java.util.logging.Filter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import javax.swing.text.StyledDocument;

import de.dal33t.powerfolder.ConfigurationEntry;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.PreferencesEntry;
import de.dal33t.powerfolder.util.PathUtils;
import de.dal33t.powerfolder.util.Reject;
import de.dal33t.powerfolder.util.StringUtils;
import de.dal33t.powerfolder.util.Util;
import de.dal33t.powerfolder.util.logging.handlers.*;

/**
 * Class to manage logging handler. This maintains up to three handlers;
 * document, file and console. The file handler is only constructed when
 * required. The logging level of our own logger namespace (APP_LOGGER) is adjusted to the minimum required
 * by the handlers, which allows Logger.isLoggable() to optimize. The root logger is fixed at SEVERE, so third
 * party debug logging is disabled entirely while runtime exceptions still get handled.
 */
public class LoggingManager {

    /** Default debug directory */
    private static final String DEBUG_DIR = "logs";

    /** File Logging file prefix */
    private static String LOGFILE_PREFIX = Constants.MISC_DIR_NAME; // "PowerFolder"
    private static String LOGFILE_SUFFIX = "-log.txt";

    /** The document handler for the DebugPanel */
    private static final DocumentHandler documentHandler;

    /** The console handler */
    private static final ConsoleHandler consoleHandler;

    /** The buffer handler */
    private static final BufferedHandler bufferedHandler;

    /** For counting */
    private static final CountingHandler countingHandler;

    /** The file handler */
    private static FileHandler fileHandler;

    /** The syslog handler, null while syslog is off */
    private static AbstractSyslogHandler syslogHandler;

    /** Connection, local name and receiver of the syslog handler, to reuse it while unchanged */
    private static String syslogTarget;

    /** Lock object when creating file handler */
    private static final Object fileHandlerLock = new Object();

    /**
     * The logger namespace of our own classes, receives the configured logging level. All other (third party)
     * loggers inherit SEVERE from the root logger, so their debug logging is disabled before any message gets
     * built. The strong reference is required to prevent the JUL LogManager from garbage collecting the logger.
     */
    private static final Logger APP_LOGGER = Logger.getLogger("de.dal33t");

    /**
     * Third party loggers fixed at WARNING: warnings and errors from Hibernate/c3p0 stay visible (the
     * DEFAULT_FILTER decides what passes), but their debug logging never gets built. Strong references are
     * required to prevent the JUL LogManager from garbage collecting these loggers.
     */
    private static final Logger[] THIRD_PARTY_LOGGERS = {Logger.getLogger("org.hibernate"),
        Logger.getLogger("com.mchange")};

    /** The document logging level */
    private static Level documentLoggingLevel;

    /** The console logging level */
    private static Level consoleLoggingLevel;

    /** The file logging level */
    private static Level fileLoggingLevel;

    /** The name of the file logging file */
    private static String fileLoggingFileName;

    /** The syslog logging level */
    private static Level syslogLoggingLevel;

    /** #2585 */
    private static boolean fileRotate;

    /** The buffered logging level */
    private static Level bufferedLoggingLevel;
    /**
     * The default filter for the handlers
     */
    private static Filter DEFAULT_FILTER = new Filter() {
        @Override
        public boolean isLoggable(LogRecord record) {
            String loggerName = record.getLoggerName();
            if (loggerName == null) {
                return false;
            }
            // Special HACK for EhCache
            if (loggerName.contains("EhCacheProvider")
                && record.getMessage() != null
                && record.getMessage().contains("Could not find configuration"))
            {
                return false;
            }

            // PFS-3277: The caller retries or reports a conflict. SqlExceptionHelper is the JDBCExceptionReporter of
            // Hibernate 5
            if (loggerName.contains("JDBCTransaction") || loggerName.contains("JDBCExceptionReporter")
                || loggerName.endsWith("SqlExceptionHelper"))
            {
                if (Util.isMySQLDeadlock(record)) {
                    return false;
                }
                String m = record.getMessage();
                if (m != null && (m.contains("SQL Error: 1213, SQLState: 40001")
                    || m.contains("SQL Error: 1020, SQLState: HY000")
                    || m.contains("Record has changed since last read")))
                {
                    return false;
                }
            }

            if (loggerName.contains("AbstractBatcher")) {
                if (Util.isStaleStateException(record.getThrown())) {
                    return false;
                }
            }

            // PFS-2199:
            if (loggerName.contains("SchemaExport")
                && record.getLevel() == Level.SEVERE
                && record.getMessage() != null)
            {
                String m = record.getMessage();
                if (m.startsWith(
                    "Index column size too large. The maximum column size is"))
                {
                    return false;
                }
                if (m.startsWith("Unsuccessful: create index")) {
                    if (m.contains("IDX_GROUP_LDAPDN")
                        || m.contains("IDX_LDAPDN")
                        || m.contains("IDX_SHIB_PID")
                        || m.contains("IDX_FIL_REL_NAME")
                        || m.contains("IDX_ORGANIZATION_LDAPDN"))
                    {
                        return false;
                    }
                }
            }

            if ((loggerName.startsWith("org.hibernate") || loggerName
                .startsWith("com.mchange"))
                && record.getLevel().intValue() > Level.FINE.intValue())
            {
                // PFS-2200:
                if (loggerName.endsWith("ReadWriteCache")
                    && record.getLevel() == Level.WARNING)
                {
                    record.setLevel(Level.FINE);
                } else if (record.getLevel() == Level.INFO) {
                    record.setLevel(Level.FINE);
                }
                return true;
            }
            return loggerName.startsWith("de.dal33t");
        }
    };

    static {
        Logger rootLogger = getRootLogger();

        // Switch logging nearly off until one of the handlers is configured.
        rootLogger.setLevel(Level.SEVERE);

        // Remove any default log handlers; we do our own logging as required.
        for (Handler handler : rootLogger.getHandlers()) {
            handler.flush();
            handler.close();
            rootLogger.removeHandler(handler);
        }

        // Create loggers, thread-safe in the static initializer.
        consoleHandler = new ConsoleHandler();
        documentHandler = new DocumentHandler();
        bufferedHandler = new BufferedHandler(200);
        countingHandler = new CountingHandler();

        rootLogger.setFilter(DEFAULT_FILTER);
        consoleHandler.setFilter(DEFAULT_FILTER);
        documentHandler.setFilter(DEFAULT_FILTER);
        bufferedHandler.setFilter(DEFAULT_FILTER);
        countingHandler.setFilter(DEFAULT_FILTER);

        for (Logger thirdPartyLogger : THIRD_PARTY_LOGGERS) {
            thirdPartyLogger.setLevel(Level.WARNING);
        }

        countingHandler.setLevel(Level.WARNING);
        rootLogger.addHandler(countingHandler);
    }

    /**
     * Set the console handler level. Add handler to root logger if this is the
     * first time.
     *
     * @param level
     */
    public static void setConsoleLogging(Level level) {
        if (consoleLoggingLevel == null) {
            getRootLogger().addHandler(consoleHandler);
        }
        consoleLoggingLevel = level;
        consoleHandler.setLevel(level);

        setMinimumBaseLoggingLevel();
    }

    /**
     * Set the document handler level. Add handler to root logger if this is the
     * first time.
     *
     * @param level
     * @param controller
     */
    public static void setDocumentLogging(Level level, Controller controller) {
        if (documentLoggingLevel == null) {
            getRootLogger().addHandler(documentHandler);
        }
        documentLoggingLevel = level;
        documentHandler.setLevel(level);

        PreferencesEntry.DOCUMENT_LOGGING.setValue(controller, level.getName());

        setMinimumBaseLoggingLevel();
    }

    /**
     * Set the file handler level. Add handler to root logger if this is the
     * first time. Create the file handler inside a synchronized block to stop
     * other threads trying to access it during construction.
     *
     * @param level
     * @param rotate
     *            to rotate the file every day
     */
    public static void setFileLogging(Level level, boolean rotate) {

        fileLoggingLevel = level;
        fileRotate = rotate;

        if (fileHandler == null) {
            createFileHandler(fileLoggingLevel);
        }

        setMinimumBaseLoggingLevel();
    }

    /**
     * Set the console handler level. Add handler to root logger if this is the
     * first time.
     *
     * @param level
     */
    public static void setBufferedLogging(Level level) {
        if (bufferedLoggingLevel == null) {
            getRootLogger().addHandler(bufferedHandler);
        }
        bufferedLoggingLevel = level;
        bufferedHandler.setLevel(level);

        setMinimumBaseLoggingLevel();
    }

    /**
     * PFS-4549: a server sends syslog whenever log.syslog.host is set, a UI client only with verbose. Level "disabled"
     * (or blank/OFF) means no syslog handler at all; an unknown level forwards WARNING and above.
     */
    public static synchronized void configureSyslogLogging(Controller controller, boolean verbose) {
        if (!verbose && controller.isUIEnabled()) {
            removeSyslogLogging();
            return;
        }
        String levelName = ConfigurationEntry.LOG_LEVEL_SYSLOG.getValue(controller);
        Level level = levelForName(levelName);
        boolean disabled = StringUtils.isBlank(levelName) || "disabled".equalsIgnoreCase(levelName.trim())
            || Level.OFF.equals(level);
        if (disabled || !ConfigurationEntry.LOG_SYSLOG_HOST.hasNonBlankValue(controller)) {
            removeSyslogLogging();
            return;
        }
        setSyslogLogging(level != null ? level : Level.WARNING, controller);
    }

    /**
     * Sets the syslog level. Keeps the running handler (thread, socket) while connection and receiver are unchanged,
     * otherwise closes it and opens a new one.
     */
    private static synchronized void setSyslogLogging(Level level, Controller controller) {
        String name;
        try {
            name = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            name = ConfigurationEntry.HOSTNAME.getValue(controller);
        }
        String logHost = ConfigurationEntry.LOG_SYSLOG_HOST.getValue(controller);
        int logPort = ConfigurationEntry.LOG_SYSLOG_PORT.getValueInt(controller);
        String connection = ConfigurationEntry.LOG_SYSLOG_CONNECTION.getValue(controller);
        boolean useTLS = connection.toUpperCase().contains("TLS");
        boolean useTCP = "TCP".equalsIgnoreCase(connection) || useTLS;
        String target = (useTLS ? "TLS" : useTCP ? "TCP" : "UDP") + " " + name + " " + logHost + ":" + logPort;

        if (syslogHandler == null || !target.equals(syslogTarget)) {
            removeSyslogLogging();
            if (useTCP) {
                TCPTLSSyslogHandler handler = new TCPTLSSyslogHandler();
                handler.init(name, logHost, logPort, useTLS);
                syslogHandler = handler;
            } else {
                UDPSyslogHandler handler = new UDPSyslogHandler();
                handler.init(name, logHost, logPort);
                syslogHandler = handler;
            }
            syslogTarget = target;
            syslogHandler.setFilter(DEFAULT_FILTER);
            getRootLogger().addHandler(syslogHandler);
        }

        syslogLoggingLevel = level;
        syslogHandler.setLevel(level);

        setMinimumBaseLoggingLevel();
    }

    /**
     * Removes and closes the syslog handler, if any.
     */
    public static synchronized void removeSyslogLogging() {
        AbstractSyslogHandler handler = syslogHandler;
        if (handler == null) {
            return;
        }
        syslogHandler = null;
        syslogTarget = null;
        syslogLoggingLevel = null;
        getRootLogger().removeHandler(handler);
        handler.close();
        setMinimumBaseLoggingLevel();
    }

    /**
     * @return the active syslog handler, null if syslog is off
     */
    static AbstractSyslogHandler getSyslogHandler() {
        return syslogHandler;
    }

    public static void clearBuffer() {
        if (bufferedHandler != null) {
            bufferedHandler.clear();
        }
    }

    /**
     * Physically create the file handler.
     * @param logLevel 
     * 
     * @param level
     */
    private static void createFileHandler(Level logLevel) {
        // Make sure nothing else tries to create the file handler concurrently.
        synchronized (fileHandlerLock) {
            try {
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd");
                String logFilename = LOGFILE_PREFIX;
                if (fileRotate) {
                    logFilename += '-';
                    logFilename += sdf.format(new Date());
                }
                logFilename += LOGFILE_SUFFIX;
                fileLoggingFileName = getDebugDir()
                    .resolve(PathUtils.removeInvalidFilenameChars(logFilename))
                    .toAbsolutePath().toString();
                fileHandler = new FileHandler(fileLoggingFileName, true);
                fileHandler.setFormatter(new LoggingFormatter(!fileRotate));
                getRootLogger().addHandler(fileHandler);
                fileHandler.setFilter(DEFAULT_FILTER);
                fileHandler.setLevel(logLevel);
            } catch (IOException e) {
                // Duh. No file logger.
                e.printStackTrace();
            }
        }
    }

    /**
     * @return the document handler document for display in the debug panel.
     */
    public static StyledDocument getLogBuffer() {
        Reject
            .ifNull(documentHandler.getLogBuffer(), "DocumentHandler not set");
        return documentHandler.getLogBuffer();
    }

    /**
     * @return the buffered handler.
     */
    public static BufferedHandler getBufferedHandler() {
        return bufferedHandler;
    }

    public static CountingHandler getCountingHandler() {
        return countingHandler;
    }

    /**
     * @return if file logging is enabled.
     */
    public static boolean isLogToFile() {
        return fileLoggingLevel != null;
    }

    /**
     * @return the document logging level.
     */
    public static Level getDocumentLoggingLevel() {
        if (documentLoggingLevel == null) {
            return Level.OFF;
        } else {
            return documentLoggingLevel;
        }
    }

    public static Level getMinimumLoggingLevel() {
        Level min = Level.OFF;
        if (documentLoggingLevel != null
            && documentLoggingLevel.intValue() < min.intValue())
        {
            min = documentLoggingLevel;
        }
        if (consoleLoggingLevel != null
            && consoleLoggingLevel.intValue() < min.intValue())
        {
            min = consoleLoggingLevel;
        }
        if (fileLoggingLevel != null
            && fileLoggingLevel.intValue() < min.intValue())
        {
            min = fileLoggingLevel;
        }
        if (bufferedLoggingLevel != null
            && bufferedLoggingLevel.intValue() < min.intValue())
        {
            min = bufferedLoggingLevel;
        }
        return min;
    }

    /**
     * Convenience method for getting the root logger.
     *
     * @return
     */
    private static Logger getRootLogger() {
        return Logger.getLogger("");
    }

    /**
     * @return the directory that the file logging is written to.
     */
    public static Path getDebugDir() {
        Path candidate = Controller.getMiscFilesLocation().resolve(DEBUG_DIR);
        if (Files.exists(candidate) && Files.isDirectory(candidate)) {
            return candidate;
        }

        try {
            Files.createDirectories(candidate);
        } catch (IOException ioe) {
            return null;
        }

        if (Files.exists(candidate) && Files.isDirectory(candidate)) {
            return candidate;
        }

        return null;
    }

    /**
     * Sets the file logging file name prefix. Should be the config name.
     *
     * @param prefix
     */
    public static void setPrefix(String prefix) {
        assert prefix != null;
        LoggingManager.LOGFILE_PREFIX = prefix;
    }

    /**
     * @return the file logging file name.
     */
    public static String getLoggingFileName() {
        synchronized (fileHandlerLock) {
            return fileLoggingFileName;
        }
    }

    /**
     * Set the logging level of our own logger namespaces to the minimum required by the handlers, so that
     * Logger.isLoggable() has the desired effect in the code. The root logger always stays at SEVERE: third
     * party loggers (Apache HttpClient wire, Hibernate, ...) inherit that level and never build debug
     * messages, while runtime exceptions still get handled.
     */
    private static void setMinimumBaseLoggingLevel() {
        Level level = Level.SEVERE;
        if (documentLoggingLevel != null
            && documentLoggingLevel.intValue() < level.intValue())
        {
            level = documentLoggingLevel;
        }
        if (consoleLoggingLevel != null
            && consoleLoggingLevel.intValue() < level.intValue())
        {
            level = consoleLoggingLevel;
        }
        synchronized (fileHandlerLock) {
            if (fileLoggingLevel != null
                && fileLoggingLevel.intValue() < level.intValue())
            {
                level = fileLoggingLevel;
            }
        }
        if (bufferedLoggingLevel != null
            && bufferedLoggingLevel.intValue() < level.intValue())
        {
            level = bufferedLoggingLevel;
        }
        if (syslogLoggingLevel != null
            && syslogLoggingLevel.intValue() < level.intValue())
        {
            level = syslogLoggingLevel;
        }
        APP_LOGGER.setLevel(level);
        getRootLogger().setLevel(Level.SEVERE);
    }

    public static Level levelForName(String levelName) {
        if (levelName == null) {
            return null;
        }
        if (levelName.equalsIgnoreCase(Level.ALL.getName())) {
            return Level.ALL;
        } else if (levelName.equalsIgnoreCase(Level.CONFIG.getName())) {
            return Level.CONFIG;
        } else if (levelName.equalsIgnoreCase(Level.FINE.getName())) {
            return Level.FINE;
        } else if (levelName.equalsIgnoreCase(Level.FINER.getName())) {
            return Level.FINER;
        } else if (levelName.equalsIgnoreCase(Level.FINEST.getName())) {
            return Level.FINEST;
        } else if (levelName.equalsIgnoreCase(Level.INFO.getName())) {
            return Level.INFO;
        } else if (levelName.equalsIgnoreCase(Level.OFF.getName())) {
            return Level.OFF;
        } else if (levelName.equalsIgnoreCase(Level.SEVERE.getName())) {
            return Level.SEVERE;
        } else if (levelName.equalsIgnoreCase(Level.WARNING.getName())
            || levelName.equalsIgnoreCase("WARN"))
        {
            return Level.WARNING;
        }
        return null;
    }

    /**
     * Re-set the file logging, to change the log file to a new date.
     */
    public static void resetFileLogging() {
        if (fileLoggingLevel != null && fileHandler != null) {

            // Close off the old one first.
            fileHandler.flush();
            fileHandler.close();

            createFileHandler(fileLoggingLevel);
        }
    }

    public synchronized static void closeFileLogging() {
        if (fileLoggingLevel != null && fileHandler != null) {

            // Close off the old one first.
            fileHandler.flush();
            fileHandler.close();

            fileHandler = null;
        }
    }

    /**
     * PFS-475
     *
     * @param maxAgeDays
     */
    public static void removeOldLogs(final int maxAgeDays) {
        java.nio.file.DirectoryStream.Filter<Path> filter = new java.nio.file.DirectoryStream.Filter<Path>() {
            @Override
            public boolean accept(Path entry) {
                if (!Files.isRegularFile(entry)) {
                    return false;
                }
                if (!entry.getFileName().toString().startsWith(LOGFILE_PREFIX)) {
                    return false;
                }
                if (!entry.getFileName().toString().contains(LOGFILE_SUFFIX)) {
                    return false;
                }
                try {
                    long msOld = System.currentTimeMillis() - Files.getLastModifiedTime(entry).toMillis();
                    int daysOld = (int) (msOld / 1000 / 60 / 60 / 24);
                    return daysOld >= maxAgeDays;
                } catch (IOException ioe) {
                    return false;
                }
            }
        };
        try (DirectoryStream<Path> oldFiles = Files.newDirectoryStream(getDebugDir(), filter)) {
            for (Path logFile : oldFiles) {
                Files.delete(logFile);
            }
        } catch (IOException ioe) {

        }
    }
}
