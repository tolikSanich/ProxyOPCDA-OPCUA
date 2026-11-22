package com.opcproxy.opcua.history;

import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.servicesets.impl.DefaultAttributeServiceSet;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DiagnosticInfo;
import org.eclipse.milo.opcua.stack.core.types.structured.*;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;

/** Перехватывает HistoryRead с releaseContinuationPoints=true (Milo 1.2 wiki). */
public class HistoryAttributeServiceSet extends DefaultAttributeServiceSet {

    private final OpcUaServer server;
    private final UaHistoryProvider provider;

    public HistoryAttributeServiceSet(OpcUaServer server, UaHistoryProvider provider) {
        super(server);
        this.server = server;
        this.provider = provider;
    }

    @Override
    public HistoryReadResponse onHistoryRead(ServiceRequestContext context, HistoryReadRequest request)
            throws UaException {
        if (!Boolean.TRUE.equals(request.getReleaseContinuationPoints())) {
            return super.onHistoryRead(context, request);
        }
        Session session = server.getSessionManager().getSession(context, request.getRequestHeader());
        HistoryReadValueId[] nodes = request.getNodesToRead();
        if (nodes == null || nodes.length == 0) throw new UaException(StatusCodes.Bad_NothingToDo);
        HistoryReadResult[] results = new HistoryReadResult[nodes.length];
        for (int i = 0; i < nodes.length; i++) results[i] = provider.release(session, nodes[i]);
        return new HistoryReadResponse(createResponseHeader(request), results, new DiagnosticInfo[0]);
    }
}