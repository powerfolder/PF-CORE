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
package de.dal33t.powerfolder.message.clientserver;

import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.NotSerializableException;
import java.io.Serializable;
import java.lang.reflect.Method;
import java.util.function.UnaryOperator;

import de.dal33t.powerfolder.light.FolderInfo;
import de.dal33t.powerfolder.util.ByteSerializer;
import de.dal33t.powerfolder.util.Reject;

/**
 * Request to execute a method on a service registred in the
 * <code>ServiceRegistry</code>
 *
 * @author <a href="mailto:totmacher@powerfolder.com">Christian Sprajc</a>
 * @version $Revision: 1.5 $
 */
public class RemoteMethodCallRequest extends Request {
    private static final long serialVersionUID = 100L;

    private String serviceId;
    private String methodName;
    private Class<?>[] methodParamTypes;
    private Object[] args;
    private byte[][] argsSerialized;

    public RemoteMethodCallRequest(String serviceId, Method method,
        Object... args)
    {
        super();
        this.serviceId = serviceId;
        this.methodName = method.getName();
        this.methodParamTypes = method.getParameterTypes();
        this.args = args;
    }

    /**
     * @return the
     * @throws IOException
     */
    public RemoteMethodCallRequest toSerzializedForm() throws IOException {
        if (args == null) {
            argsSerialized = null;
            return this;
        }
        if (args.length == 0) {
            argsSerialized = new byte[0][0];
            return this;
        }
        argsSerialized = new byte[args.length][0];
        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            if (arg == null) {
                argsSerialized[i] = null;
                continue;
            }
            if (arg instanceof Serializable) {
                argsSerialized[i] = ByteSerializer.serializeStatic(
                    (Serializable) arg, false);
            } else {
                throw new NotSerializableException(
                    "Argument not serializable: " + arg);
            }
        }
        args = null;
        return this;
    }

    public String getServiceId() {
        return serviceId;
    }

    /**
     * INT-1843: resolves on the service interface, so a call never reaches a public method of the implementation that
     * the interface does not declare.
     */
    public Method getMethod(Class<?> serviceInterface) throws NoSuchMethodException {
        if (!serviceInterface.isInterface()) {
            throw new NoSuchMethodException(serviceInterface.getName() + ": not a service interface");
        }
        return serviceInterface.getMethod(methodName, methodParamTypes);
    }

    public String getMethodName() {
        return methodName;
    }

    public Class<?>[] getArgsTypes() {
        return methodParamTypes;
    }

    /**
     * INT-1988: the arguments for the receiver to act on. Read from their serialized form only, with every
     * {@link FolderInfo} in them - also inside FileInfos, permissions, invitations, accounts and collections - replaced
     * by {@code folderResolver}. Arguments sent without the serialized form cannot be resolved and are refused. The
     * only way to read the arguments: none keeps the FolderInfos as the sender claims them.
     *
     * @param folderResolver
     *            returns the receiver's own instance of the folder a received FolderInfo names
     */
    public Object[] getArgs(UnaryOperator<FolderInfo> folderResolver) throws IOException, ClassNotFoundException {
        Reject.ifNull(folderResolver, "Folder resolver is null");
        if (argsSerialized == null) {
            if (args != null && args.length > 0) {
                throw new InvalidObjectException(this + ": arguments not in serialized form");
            }
            return args;
        }
        UnaryOperator<Object> resolver = o -> o instanceof FolderInfo ? folderResolver.apply((FolderInfo) o) : o;
        Object[] resolved = new Object[argsSerialized.length];
        for (int i = 0; i < argsSerialized.length; i++) {
            byte[] buf = argsSerialized[i];
            resolved[i] = buf != null ? ByteSerializer.deserializeStatic(buf, false, resolver) : null;
        }
        args = resolved;
        return resolved;
    }

    public String toString() {
        return "RemoteCall(" + getRequestId() + ") on '" + serviceId
            + "', Method " + methodName + ", args "
            + (methodParamTypes != null ? methodParamTypes.length : "n/a");
    }
}
