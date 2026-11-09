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
package de.dal33t.powerfolder.light;

import com.google.protobuf.AbstractMessage;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.Controller;
import de.dal33t.powerfolder.d2d.D2DObject;
import de.dal33t.powerfolder.protocol.NodeInfoProto;
import de.dal33t.powerfolder.protocol.ServerInfoProto;
import de.dal33t.powerfolder.util.Base64;
import de.dal33t.powerfolder.util.Reject;
import de.dal33t.powerfolder.util.Util;
import org.hibernate.annotations.Cache;
import org.hibernate.annotations.CacheConcurrencyStrategy;

import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.JoinColumn;
import javax.persistence.ManyToOne;
import java.io.ObjectStreamField;
import java.io.Serializable;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Date;

import static de.dal33t.powerfolder.util.StringUtils.isBlank;

/**
 * Contains important information about a server
 *
 * @author Christian Sprajc
 * @version $Revision$
 */
@Entity
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
public class ServerInfo implements Serializable, D2DObject {
    /*
     * WARNING: Changing this value causes SIGNIFICANT problems and is virtually never the right
     * move: every serialized instance becomes unreadable (InvalidClassException) - stored folder
     * databases as well as wire messages from nodes still running the old value. Adding fields
     * is a serialization-COMPATIBLE change under the SAME UID; see the detailed note on
     * FolderInfo#serialVersionUID.
     */
    private static final long serialVersionUID = 100L;
    /** INT-1801: the serialized fields - all but the validation code. Add every new serializable field here. */
    private static final ObjectStreamField[] serialPersistentFields = {
        new ObjectStreamField("id", String.class),
        new ObjectStreamField("node", MemberInfo.class),
        new ObjectStreamField("webUrl", String.class),
        new ObjectStreamField("httpTunnelUrl", String.class),
        new ObjectStreamField("validationReceived", Date.class),
        new ObjectStreamField("validationSend", Date.class),
        new ObjectStreamField("federationVersion", String.class),
        new ObjectStreamField("lastUpTime", Date.class)
    };
    public static final String PROPERTYNAME_ID = "id";
    public static final String PROPERTYNAME_NODE = "node";
    public static final String PROPERTYNAME_WEB_URL = "webUrl";
    public static final String PROPERTYNAME_LAST_UP_TIME = "lastUpTime";

    @Id
    private String id;

    @ManyToOne
    @JoinColumn(name = "memberInfo_id")
    private MemberInfo node;
    private String webUrl;
    private String httpTunnelUrl;
    /**
     * INT-1801: Federation handshake secret - never leaves the server: not in {@link #serialPersistentFields}. A
     * transient field would not be mapped by Hibernate 3. Guarded by ServerInfoDAOsqlImplTest (PF-PRO).
     */
    private String validationCode;
    private Date validationReceived;
    private Date validationSend;
    private String federationVersion;
    private Date lastUpTime;

    protected ServerInfo() {
        // NOP - only for Hibernate
    }

    private ServerInfo(MemberInfo node, String webUrl, String httpTunnelUrl) {
        super();
        this.node = node;
        this.webUrl = webUrl;
        this.httpTunnelUrl = httpTunnelUrl;
        if (node != null) {
            // Cluster server
            this.id = node.id;
        } else {
            // Federated service:
            Reject.ifBlank(webUrl, "webUrl is blank");
            webUrl = Util.removeLastSlashFromURI(webUrl.toLowerCase());
            this.id = webUrl;
        }
        this.federationVersion = Controller.FEDERATION_VERSION;
        Reject.ifBlank(this.id, "Unable to set ID of ServerInfo");
    }

    /**
     * Init from D2D message
     *
     * @param message Message to use data from
     **/
    public ServerInfo(AbstractMessage message) {
        initFromD2D(message);
    }

    /**
     * PFC-2455: Creates a {@link ServerInfo} instance representing a server of
     * the local cluster.
     *
     * @param node          the node information to connect to.
     * @param webUrl
     * @param httpTunnelUrl
     * @return an {@link ServerInfo} object that represents a local server.
     * @see #isClusterServer()
     * @see #isClusterServer()
     */
    public static ServerInfo newClusterServer(MemberInfo node, String webUrl,
                                              String httpTunnelUrl) {
        return new ServerInfo(node, webUrl, httpTunnelUrl);
    }

    /**
     * PFC-2455: Creates a {@link ServerInfo} instance representing a federation
     * service
     *
     * @param webUrl
     * @param httpTunnelUrl
     * @return an {@link ServerInfo} object that represents the federated
     * service.
     */
    public static ServerInfo newFederatedService(String webUrl,
                                                 String httpTunnelUrl) {
        return new ServerInfo(null, webUrl, httpTunnelUrl);
    }

    /**
     * PFC-2455
     *
     * @return true if this represents a server of the local cluster serving.
     */
    public boolean isClusterServer() {
        return node != null;
    }

    /**
     * PFC-2455
     *
     * @return true if this represents a federation remote service.
     */
    public boolean isFederatedService() {
        return node == null;
    }

    public MemberInfo getNode() {
        return node;
    }

    public void setNode(MemberInfo node) {
        Reject.ifNull(node, "Node is null");
        this.node = node;
        this.id = node.id;
    }

    public String getWebUrl() {
        return webUrl;
    }

    public void setWebUrl(String webUrl) {
        this.webUrl = webUrl;
    }

    /**
     * @param uri
     * @return the absolute URL for the URI at the server/service. Exactly one slash joins the two,
     *         whether or not the configured web URL was written with a trailing one.
     */
    public String getURL(String uri) {
        String theBaseURL = webUrl;
        if (theBaseURL == null) {
            theBaseURL = "";
        }
        if (uri == null || isBlank(uri)) {
            return theBaseURL;
        }
        boolean baseEndsWithSlash = theBaseURL.endsWith("/");
        boolean uriStartsWithSlash = uri.startsWith("/");
        if (baseEndsWithSlash && uriStartsWithSlash) {
            // "https://host/" + "/files/..." used to make "https://host//files/...". A browser keeps
            // that empty segment, and whoever reads the path back counts one segment too many.
            return theBaseURL + uri.substring(1);
        }
        if (!baseEndsWithSlash && !uriStartsWithSlash) {
            return theBaseURL + "/" + uri;
        }
        return theBaseURL + uri;
    }

    /**
     * @param folder the folder.
     * @return the URL to the given folder.
     */
    public String getURL(FolderInfo folder) {
        String uri = "/files/";
        String snippet = Base64.encode4URL(folder.getId());
        if (snippet.endsWith("=")) {
            snippet = snippet.substring(0, snippet.length() - 1);
        }
        if (snippet.endsWith("=")) {
            snippet = snippet.substring(0, snippet.length() - 1);
        }
        uri += Util.encodeForURL(snippet);
        return getURL(uri);
    }

    public String getHTTPTunnelUrl() {
        return httpTunnelUrl;
    }

    public URI getClientWebSocketURI() {
        if (webUrl == null) {
            return null;
        }
        String websocketBaseUrl =  webUrl.replace("http://", "ws://").replace("https://", "wss://");
        try {
            return new URI(Util.removeLastSlashFromURI(websocketBaseUrl) + Constants.WEBSOCKET_CLIENT_URI + "/" + id);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    public void setHTTPTunnelUrl(String httpTunnelUrl) {
        this.httpTunnelUrl = httpTunnelUrl;
    }

    public String getId() {
        return id;
    }

    public String getName() {
        if (isFederatedService()) {
            return webUrl;
        }
        return node.getNick();
    }

    public void migrateId() {
        if (node != null) {
            this.id = node.id;
        }
    }

    @Override
    public int hashCode() {
        final int prime = 31;
        int result = 1;
        result = prime * result + ((node == null) ? 0 : node.hashCode());
        return result;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (obj == null)
            return false;
        if (!(obj instanceof ServerInfo))
            return false;
        final ServerInfo other = (ServerInfo) obj;
        if (id == null) {
            return other.id == null;
        } else return id.equals(other.id);
    }

    public String toString() {
        if (isFederatedService()) {
            return "Federated service: " + webUrl;
        }
        return "Server " + node.nick + '/' + node.networkId + '/' + node.id
                + ", web: " + webUrl + ", tunnel: " + httpTunnelUrl;
    }

    /**
     * PF-768: Methods below are for the federation service validation process to build mutual trust relationships
     * between the nodes of a federation network. A federation service is trusted if he has sent and received a
     * validation/confirmation.
     */
    public Date getValidationReceived() {
        return validationReceived;
    }

    public void setValidationReceived(Date validationReceived) {
        this.validationReceived = validationReceived;
    }

    public Date getValidationSend() { return validationSend; }

    public void setValidationSend(Date validationSend) {
        this.validationSend = validationSend;
    }

    public String getValidationCode() {
        return validationCode;
    }

    public void setValidationCode(String validationCode) {
        this.validationCode = validationCode;
    }

    public boolean isValidated() {
        return (validationReceived != null && validationSend != null);
    }

    public Date getLastUpTime() { return lastUpTime; }

    public void setLastUpTime(Date lastUpTime) { this.lastUpTime = lastUpTime; }

    public void updateLastUpTime() { this.lastUpTime = new Date(); }

    /**
     * Init from D2D message
     *
     * @param message Message to use data from
     **/
    @Override
    public void initFromD2D(AbstractMessage message) {
        if (message instanceof ServerInfoProto.ServerInfo) {
            ServerInfoProto.ServerInfo proto = (ServerInfoProto.ServerInfo) message;
            this.node = new MemberInfo(proto.getNodeInfo());
            this.webUrl = proto.getHttpUrl();
        }
    }

    /**
     * Convert to D2D message
     *
     * @return Converted D2D message
     **/
    @Override
    public AbstractMessage toD2D() {
        ServerInfoProto.ServerInfo.Builder builder = ServerInfoProto.ServerInfo.newBuilder();
        builder.setClazzName(this.getClass().getSimpleName());
        if (this.node != null) builder.setNodeInfo((NodeInfoProto.NodeInfo) this.node.toD2D());
        if (this.webUrl != null) builder.setHttpUrl(this.webUrl);
        return builder.build();
    }


    /**
     * PF-1289/PF-453: Backwards compatibility for federation with version <= 11.6..
     */
    public void setFederationVersion(String version) {
        federationVersion = version;
    }

    public String getFederationVersion() {
        return federationVersion;
    }
}
