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
 *
 */
package de.dal33t.powerfolder.skin;

import java.nio.file.Path;
import java.util.Properties;

/**
 * Base class for own skins. The client always runs FlatLaf (light or dark, following the OS); a skin contributes its
 * icons and its brand colour.
 */
public abstract class AbstractSkin implements Skin {

    public abstract Properties getIconsProperties();

    public abstract String getName();

    public abstract String getID();

    /**
     * @return the classpath path of the skin's synth.xml. Only its "Primary color" BACKGROUND entry is read: it
     *         becomes the FlatLaf accent colour (see {@code LookAndFeelSupport}).
     */
    public abstract Path getDefaultSynthXMLPath();
}
