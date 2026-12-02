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
package de.dal33t.powerfolder.clientserver;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import de.dal33t.powerfolder.security.Organization;

public class GroupFilterModel implements Serializable {
    private static final long serialVersionUID = 100L;

    private String queryname;
    private String organizationOID = Organization.FILTER_MATCH_ALL;
    private List<String> adminOfOrganizationOIDs;

    private boolean withoutMembers;
    private boolean hasSubgroups;
    private boolean withoutFolders;
    private boolean topLevel;
    private boolean searchFolders = true;

    private List<String> groupOIDs;
    private List<String> ownGroupOIDs;

    private int maxResults;

    /**
     * PFS-5770: How many matches to skip, so a page can be cut by the query instead of in memory.
     * Only meaningful together with {@link #maxResults}; zero starts at the first match.
     */
    private int firstResult;

    public static GroupFilterModel all(int maxResults) {
        GroupFilterModel filterModel = new GroupFilterModel();
        filterModel.maxResults = maxResults;
        return filterModel;
    }

    // Getter and Setter

    public int getMaxResults() {
        return maxResults;
    }

    public void setMaxResults(int maxResults) {
        this.maxResults = maxResults;
    }

    public String getQueryname() {
        return queryname;
    }

    /** PFS-6060: the search as typed - "*" the only wildcard, "%" and "_" match themselves (escaped by the server) */
    public void setQueryname(String queryname) {
        /* A search keyword with a space at either end found nothing: it goes into a LIKE as
           "%00_testsite2 %". Same normalisation as setUsername above. */
        this.queryname = queryname != null ? queryname.trim() : null;
    }

    public String getMemberOfOrganizationOID() {
        return organizationOID;
    }

    public void setMemberOfOrganizationOID(String organizationOID) {
        this.organizationOID = organizationOID;
    }

    public boolean isMemberOfAnyOrganization() {
        return Organization.FILTER_MATCH_ALL.equals(organizationOID);
    }

    public List<String> getAdminOfOrganizationOIDs() {
        return adminOfOrganizationOIDs;
    }

    public void setAdminOfOrganizationOIDs(List<String> orgOIDs) {
        adminOfOrganizationOIDs = orgOIDs;
    }

    public void addAdminOfOrganizationOIDs(String orgOID) {
        if (orgOID == null) {
            return;
        }
        if (adminOfOrganizationOIDs == null) {
            adminOfOrganizationOIDs = new ArrayList<>();
        }
        adminOfOrganizationOIDs.add(orgOID);
    }

    /**
     * @return {@code true} to only match groups that have no member accounts.
     */
    public boolean isWithoutMembers() {
        return withoutMembers;
    }

    public void setWithoutMembers(boolean withoutMembers) {
        this.withoutMembers = withoutMembers;
    }

    /**
     * @return {@code true} to only match groups that have at least one child
     *         group (Nested Groups).
     */
    public boolean isHasSubgroups() {
        return hasSubgroups;
    }

    public void setHasSubgroups(boolean hasSubgroups) {
        this.hasSubgroups = hasSubgroups;
    }

    /**
     * @return {@code true} to only match groups that have no folders.
     */
    public boolean isWithoutFolders() {
        return withoutFolders;
    }

    public void setWithoutFolders(boolean withoutFolders) {
        this.withoutFolders = withoutFolders;
    }

    /**
     * @return {@code true} to only match top-level groups, i.e. groups that
     *         have no parent group (Nested Groups).
     */
    public boolean isTopLevel() {
        return topLevel;
    }

    public void setTopLevel(boolean topLevel) {
        this.topLevel = topLevel;
    }

    /**
     * @return {@code true} to also match groups by the name of their assigned
     *         folders. Gated by the caller (e.g. minimum input length).
     */
    public boolean isSearchFolders() {
        return searchFolders;
    }

    public void setSearchFolders(boolean searchFolders) {
        this.searchFolders = searchFolders;
    }

    /**
     * @return the OIDs to restrict the result to, or {@code null} for no
     *         restriction. An empty list matches no groups.
     */
    public List<String> getGroupOIDs() {
        return groupOIDs;
    }

    /**
     * Restricts the result to the given group OIDs (e.g. the groups a group
     * admin is a member of). {@code null} means no restriction.
     */
    public void setGroupOIDs(List<String> groupOIDs) {
        this.groupOIDs = groupOIDs;
    }

    /**
     * @return the OIDs found in addition to the organization scope, or {@code null} for none.
     */
    public List<String> getOwnGroupOIDs() {
        return ownGroupOIDs;
    }

    /**
     * PFS-5970: Groups found whatever their organization - the caller's own groups (member or group admin). Without
     * them an organization admin found an own group of no or another organization only in the unfiltered list, never
     * by name or ID.
     */
    public void setOwnGroupOIDs(List<String> ownGroupOIDs) {
        this.ownGroupOIDs = ownGroupOIDs;
    }

    /**
     * @return how many matches to skip before the first returned one.
     */
    public int getFirstResult() {
        return firstResult;
    }

    /**
     * Skips the given number of matches. Together with
     * {@link #setMaxResults(int)} this cuts one page out of the result in the
     * query, instead of loading everything and slicing it afterwards.
     */
    public void setFirstResult(int firstResult) {
        this.firstResult = firstResult;
    }

    // Logic

    public void reset() {
        queryname = null;
        maxResults = 0;
        adminOfOrganizationOIDs = null;
        organizationOID = Organization.FILTER_MATCH_ALL;
        withoutMembers = false;
        hasSubgroups = false;
        withoutFolders = false;
        topLevel = false;
        searchFolders = true;
        groupOIDs = null;
        ownGroupOIDs = null;
        firstResult = 0;
    }
}
