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
package de.dal33t.powerfolder.message.clientserver;

import com.google.protobuf.AbstractMessage;
import de.dal33t.powerfolder.d2d.D2DObject;
import de.dal33t.powerfolder.message.Message;
import de.dal33t.powerfolder.protocol.ShareLinkInfoProto;
import de.dal33t.powerfolder.util.LoginUtil;

import java.util.Date;

public class ShareLinkInfo extends Message implements D2DObject {

    /**
     * INT-1989: Stands for the password of a protected link - a link password never leaves the server. It has the
     * form of a hash, so a device that sends it back unchanged keeps the password of the link.
     */
    public static final String PASSWORD_SET = LoginUtil.ARGON2_DIGEST + ":set";

    private int downloads;
    private Date expirationDate;
    private String fileRelativePath;
    private String folderId;
    private String id;
    private int maxDownloads;
    private String password;
    private boolean uploadEnabled;
    private String url;

    public ShareLinkInfo() {
    }

    /**
     * Init from D2D message
     *
     * @param message Message to use data from
     **/
    public ShareLinkInfo(AbstractMessage message) {
        initFromD2D(message);
    }

    public int getDownloads() {
        return downloads;
    }

    public void setDownloads(int downloads) {
        this.downloads = downloads;
    }

    public Date getExpirationDate() {
        return expirationDate;
    }

    public void setExpirationDate(Date expirationDate) {
        this.expirationDate = expirationDate;
    }

    public String getFileRelativePath() {
        return fileRelativePath;
    }

    public void setFileRelativePath(String fileRelativePath) {
        this.fileRelativePath = fileRelativePath;
    }

    public String getFolderId() {
        return folderId;
    }

    public void setFolderId(String folderId) {
        this.folderId = folderId;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public int getMaxDownloads() {
        return maxDownloads;
    }

    public void setMaxDownloads(int maxDownloads) {
        this.maxDownloads = maxDownloads;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public boolean isUploadEnabled() {
        return uploadEnabled;
    }

    public void setUploadEnabled(boolean uploadEnabled) {
        this.uploadEnabled = uploadEnabled;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    /**
     * Init from D2D message
     *
     * @param message Message to use data from
     **/
    @Override
    public void initFromD2D(AbstractMessage message) {
        if (message instanceof ShareLinkInfoProto.ShareLinkInfo) {
            ShareLinkInfoProto.ShareLinkInfo proto = (ShareLinkInfoProto.ShareLinkInfo) message;
            this.downloads = proto.getDownloads();
            if (proto.getExpirationDate() >= 0) {
                this.expirationDate = new Date(proto.getExpirationDate());
            }
            this.fileRelativePath = proto.getFileRelativePath();
            this.folderId = proto.getFolderId();
            this.id = proto.getId();
            this.maxDownloads = proto.getMaxDownloads();
            this.password = proto.getPassword();
            this.uploadEnabled = proto.getUploadEnabled();
            this.url = proto.getUrl();
        }
    }

    /**
     * Convert to D2D message
     *
     * @return Converted D2D message
     **/
    @Override
    public AbstractMessage toD2D() {
        ShareLinkInfoProto.ShareLinkInfo.Builder builder = ShareLinkInfoProto.ShareLinkInfo.newBuilder();
        builder.setClazzName(this.getClass().getSimpleName());
        builder.setDownloads(this.downloads);
        if (this.expirationDate != null) {
            builder.setExpirationDate(this.expirationDate.getTime());
        } else {
            builder.setExpirationDate(-1);
        }
        if (this.fileRelativePath != null) builder.setFileRelativePath(this.fileRelativePath);
        if (this.folderId != null) builder.setFolderId(this.folderId);
        if (this.id != null) builder.setId(this.id);
        builder.setMaxDownloads(this.maxDownloads);
        if (this.password != null) builder.setPassword(this.password);
        builder.setUploadEnabled(this.uploadEnabled);
        if (this.url != null) builder.setUrl(this.url);
        return builder.build();
    }

}
