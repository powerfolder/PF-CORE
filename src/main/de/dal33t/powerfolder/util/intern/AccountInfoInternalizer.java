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
package de.dal33t.powerfolder.util.intern;

import de.dal33t.powerfolder.light.AccountInfo;
import de.dal33t.powerfolder.util.StringUtils;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * To internalize {@link AccountInfo}s: one current instance per account OID. PFC-3689: safe for parallel use, reading
 * takes no lock.
 *
 * @author sprajc
 */
public class AccountInfoInternalizer implements Internalizer<AccountInfo> {
    /** Strong: an entry stays until restart, as before. */
    private final ConcurrentMap<String, AccountInfo> instances = new ConcurrentHashMap<>();

    @Override
    public AccountInfo intern(AccountInfo accountInfo) {
        // INT-1994: Accounts without oid equal each other - the account of a server, one a member names - never share
        if (accountInfo == null || StringUtils.isBlank(accountInfo.getOID())) {
            return accountInfo;
        }
        AccountInfo current = instances.get(accountInfo.getOID());
        if (current != null) {
            return current;
        }
        if (StringUtils.isBlank(accountInfo.getUsername())) {
            return accountInfo;
        }
        current = instances.putIfAbsent(accountInfo.getOID(), accountInfo);
        return current != null ? current : accountInfo;
    }

    @Override
    public AccountInfo rename(AccountInfo accountInfo) {
        if (accountInfo == null || StringUtils.isBlank(accountInfo.getOID())) {
            return accountInfo;
        }
        return instances.compute(accountInfo.getOID(),
            (oid, current) -> current != null && hasSameUsernameOrDisplayName(current, accountInfo)
                ? current : accountInfo);
    }

    /** Only a new username together with a new display name replaces the instance, as before. */
    private static boolean hasSameUsernameOrDisplayName(AccountInfo current, AccountInfo accountInfo) {
        return Objects.equals(current.getUsername(), accountInfo.getUsername())
            || Objects.equals(current.getDisplayName(), accountInfo.getDisplayName());
    }
}
