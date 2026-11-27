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
package de.dal33t.powerfolder.net;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.dal33t.powerfolder.light.MemberInfo;
import de.dal33t.powerfolder.util.AllowListObjectInputFilter;
import de.dal33t.powerfolder.util.Reject;

/**
 * Container for saving and loading nodes. This class is not Thread-safe.
 * <p>
 * TODO Bytekeeper Please add a NodeListTest!
 *
 * @author Dennis "Dante" Waldherr
 * @version $Revision$
 */
public class NodeList {
    private static final Set<String> NODE_LIST_CLASSES = AllowListObjectInputFilter.classes(MemberInfo.SERIAL_CLASSES,
        "java.util.ArrayList", "java.util.HashSet");

    private List<MemberInfo> nodeList;
    private Set<MemberInfo> friendsSet;
    private Set<MemberInfo> serversSet;

    public NodeList() {
    }

    /**
     * Initalizes this nodelist with the given collection of nodes.
     *
     * @param nodes
     *            the nodes to include.
     * @param friends
     *            the friends to include.
     */
    public NodeList(Collection<MemberInfo> nodes,
        Collection<MemberInfo> friends, Collection<MemberInfo> servers)
    {
        nodeList = new ArrayList<MemberInfo>(nodes);
        if (friends != null) {
            friendsSet = new HashSet<MemberInfo>(friends);
        }
        if (servers != null) {
            serversSet = new HashSet<MemberInfo>(servers);
        }
    }

    public boolean isEmpty() {
        return (nodeList == null || nodeList.isEmpty())
            && (friendsSet == null || friendsSet.isEmpty())
            && (serversSet == null || serversSet.isEmpty());
    }

    /**
     * Returns the Set containing the friends.
     *
     * @return
     */
    public Set<MemberInfo> getFriendsSet() {
        if (friendsSet == null) {
            friendsSet = new HashSet<MemberInfo>();
        }

        return friendsSet;
    }

    /**
     * Returns the Set containing the servers.
     *
     * @return
     */
    public Set<MemberInfo> getServersSet() {
        if (serversSet == null) {
            serversSet = new HashSet<MemberInfo>();
        }

        return serversSet;
    }

    /**
     * Returns the List containing the supernodes.
     *
     * @return
     */
    public List<MemberInfo> getNodeList() {
        if (nodeList == null) {
            nodeList = new ArrayList<MemberInfo>();
        }

        return nodeList;
    }

    /**
     * Initializes this NodeList with the data from the given InputStream.
     *
     * @param in
     * @throws IOException
     */
    public void load(InputStream in) throws IOException, ClassNotFoundException
    {
        load(new ObjectInputStream(new BufferedInputStream(in)));
    }

    private void load(ObjectInputStream oin) throws IOException, ClassNotFoundException {
        try {
            // Create new Lists/Sets instead of using those loaded.
            // This makes the use of this class independed from the
            // implementation of the saved objects.
            nodeList = copyNodes(oin.readObject(), new ArrayList<MemberInfo>());

            // Friendlist is optional
            Object next = oin.readObject();
            if (next != null) {
                friendsSet = copyNodes(next, new HashSet<MemberInfo>());
            }

            // Servers are optional
            next = oin.readObject();
            if (next != null) {
                serversSet = copyNodes(next, new HashSet<MemberInfo>());
            }
        } catch (EOFException e) {
            // Ignore
        } finally {
            try {
                oin.close();
            } catch (Throwable t) {
            }
        }
    }

    /**
     * INT-1991: Copies the nodes of a loaded collection, refuses other elements.
     *
     * @throws ClassCastException
     *             if the collection holds anything else than nodes
     */
    private static <C extends Collection<MemberInfo>> C copyNodes(Object nodes, C target) {
        for (Object node : (Collection<?>) nodes) {
            target.add((MemberInfo) node);
        }
        return target;
    }

    /**
     * Saves this NodeLists contents to the given OutputStream.
     *
     * @param out
     * @throws IOException
     */
    public void save(OutputStream out) throws IOException {
        ObjectOutputStream oout = new ObjectOutputStream(out);

        oout.writeObject(nodeList);
        oout.writeObject(friendsSet);
        oout.writeObject(serversSet);

        oout.flush();
    }

    /**
     * Initializes this NodeList with the data from the given File.
     *
     * @param file
     * @throws IOException
     */
    public void load(Path file) throws IOException, ClassNotFoundException {
        InputStream in = Files.newInputStream(file);
        load(in);
        in.close();
    }

    /**
     * Loads the list from a url.
     *
     * @param url
     *            the url to load the nodefile from
     * @return if succeeded
     * @throws IOException
     * @throws ClassNotFoundException
     */
    public boolean load(URL url) throws IOException, ClassNotFoundException {
        Reject.ifNull(url, "URL is null");
        Object content = url.getContent();
        if (content instanceof InputStream) {
            // INT-1991: Only the classes of a node list, whoever answers
            load(AllowListObjectInputFilter.open((InputStream) content, url.toString(),
                AllowListObjectInputFilter.MAX_BYTES, NODE_LIST_CLASSES));
            return true;
        }
        return false;
    }

    /**
     * Saves this NodeLists contents to the given File.
     *
     * @param file
     * @throws IOException
     */
    public void save(Path file) throws IOException {
        OutputStream out = Files.newOutputStream(file);
        save(out);
        out.close();
    }
}
