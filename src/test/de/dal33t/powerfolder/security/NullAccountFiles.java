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
 */
package de.dal33t.powerfolder.security;

import de.dal33t.powerfolder.light.AccountInfo;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.ObjectStreamConstants;
import java.io.OutputStream;

/**
 * The account of a server in a file: as stored now, and as earlier versions stored it - under the name of the
 * anonymous class {@link SecurityManagerClient#LEGACY_NULL_ACCOUNT_CLASS}.
 */
public final class NullAccountFiles {

    private NullAccountFiles() {
    }

    /** @return the account {@link SecurityManagerClient#getAccountInfo} hands out for a server */
    public static AccountInfo nullAccount() {
        return SecurityManagerClient.NULL_ACCOUNT;
    }

    /** @return an account that {@link #legacyStream} writes as earlier versions wrote {@link #nullAccount()} */
    public static AccountInfo legacyAccount() {
        return new LegacyAccount();
    }

    /**
     * @return a stream that writes {@link #legacyAccount()} under the legacy class name: no fields, serial version 1,
     *         no writeObject - the class descriptor earlier versions wrote for the anonymous class
     */
    public static ObjectOutputStream legacyStream(OutputStream out) throws IOException {
        return new ObjectOutputStream(out) {
            @Override
            protected void writeClassDescriptor(ObjectStreamClass desc) throws IOException {
                if (desc.forClass() != LegacyAccount.class) {
                    super.writeClassDescriptor(desc);
                    return;
                }
                writeUTF(SecurityManagerClient.LEGACY_NULL_ACCOUNT_CLASS);
                writeLong(desc.getSerialVersionUID());
                writeByte(ObjectStreamConstants.SC_SERIALIZABLE);
                writeShort(0);
            }
        };
    }

    private static final class LegacyAccount extends AccountInfo {
        private static final long serialVersionUID = 1L;

        LegacyAccount() {
            super(null, null);
        }
    }
}
