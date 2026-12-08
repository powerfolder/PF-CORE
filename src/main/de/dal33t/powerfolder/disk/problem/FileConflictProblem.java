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
package de.dal33t.powerfolder.disk.problem;

import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.disk.Folder;
import de.dal33t.powerfolder.light.FileInfo;
import de.dal33t.powerfolder.ui.WikiLinks;
import de.dal33t.powerfolder.ui.e2ee.CryptomatorSupport;
import de.dal33t.powerfolder.ui.wizard.PFWizard;
import de.dal33t.powerfolder.util.Reject;
import de.dal33t.powerfolder.util.Translation;

public class FileConflictProblem extends ResolvableProblem {

    private FileInfo fInfo;

    public FileConflictProblem(FileInfo fInfo) {
        Reject.ifNull(fInfo, "FileInfo");
        this.fInfo = fInfo;
    }

    public FileInfo getFileInfo() {
        return fInfo;
    }

    @Override
    public String getDescription() {
        return Translation.get("file_conflict_problem.description",
            CryptomatorSupport.displayName(fInfo.getFolderInfo()) + '/'
                + fInfo.getRelativeName());
    }

    @Override
    public String getWikiLinkKey() {
        return WikiLinks.PROBLEM_FILE_CONFLICT;
    }

    @Override
    public int hashCode() {
        int prime = 31;
        int result = 1;
        result = prime * result + (fInfo == null ? 0 : fInfo.hashCode());
        return result;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (obj == null)
            return false;
        if (getClass() != obj.getClass())
            return false;
        FileConflictProblem other = (FileConflictProblem) obj;
        if (fInfo == null) {
            if (other.fInfo != null)
                return false;
        } else if (!fInfo.equals(other.fInfo))
            return false;
        return true;
    }

    public Folder getFolder(final Controller controller) {
        return fInfo.getFolder(controller.getFolderRepository());
    }

    @Override
    public Runnable resolution(final Controller controller) {
        return new Runnable() {
            public void run() {
                Folder folder = controller.getFolderRepository().getFolder(fInfo.getFolderInfo());
                PFWizard.openSingleFileRestoreWizard(controller, folder, fInfo, fInfo);
            }
        };
    }

    @Override
    public String getResolutionDescription() {
        return Translation.get("file_conflict_problem.soln_desc");
    }

}
